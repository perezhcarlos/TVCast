import AppKit
import AVFoundation
import CoreGraphics
import Combine
import Darwin
import Foundation

// MARK: - Line splitting

/// Splits a byte stream into UTF-8 lines. Pipe readability handlers call it from
/// a background queue, so the state is lock-protected.
final class LineBuffer: @unchecked Sendable {
    private let lock = NSLock()
    private var pending = Data()
    private var closed = false

    /// Appends bytes and returns every complete line (without the newline).
    func append(_ data: Data) -> [String] {
        lock.lock()
        defer { lock.unlock() }
        pending.append(data)
        var lines: [String] = []
        while let newline = pending.firstIndex(of: 0x0A) {
            lines.append(Self.decode(pending[pending.startIndex..<newline]))
            pending.removeSubrange(pending.startIndex...newline)
        }
        return lines
    }

    /// Marks EOF. Returns the trailing partial line (if any) and whether this was
    /// the first call, so EOF is handled exactly once.
    func close() -> (rest: [String], first: Bool) {
        lock.lock()
        defer { lock.unlock() }
        guard !closed else { return ([], false) }
        closed = true
        let rest = pending.isEmpty ? [] : [Self.decode(pending[...])]
        pending.removeAll()
        return (rest, true)
    }

    private static func decode(_ bytes: Data) -> String {
        var s = String(decoding: bytes, as: UTF8.self)
        if s.hasSuffix("\r") { s.removeLast() }
        return s
    }
}

// MARK: - Child process

/// A `Process` with line-oriented stdout/stderr and a single exit callback that
/// fires (on the main actor) after the process ended and both pipes were drained.
final class ChildProcess: @unchecked Sendable {
    struct Exit: Sendable {
        let status: Int32
        let signaled: Bool

        var description: String { signaled ? "signal \(status)" : "exit code \(status)" }
    }

    typealias LineSink = @MainActor @Sendable ([String]) -> Void
    typealias ExitSink = @MainActor @Sendable (Exit) -> Void

    let commandLine: String
    private let process = Process()
    private let stdoutPipe = Pipe()
    private let stderrPipe = Pipe()
    private let lock = NSLock()
    private var finished = false

    init(executable: URL, arguments: [String], environment: [String: String], directory: URL) {
        process.executableURL = executable
        process.arguments = arguments
        process.environment = environment
        process.currentDirectoryURL = directory
        process.standardInput = FileHandle.nullDevice
        process.standardOutput = stdoutPipe
        process.standardError = stderrPipe
        commandLine = ([executable.path] + arguments).map(ChildProcess.shellQuote).joined(separator: " ")
    }

    var pid: pid_t { process.processIdentifier }
    var isRunning: Bool { process.isRunning }

    func run(onStdout: @escaping LineSink, onStderr: @escaping LineSink, onExit: @escaping ExitSink) throws {
        let group = DispatchGroup()
        attach(stdoutPipe, group: group, sink: onStdout)
        attach(stderrPipe, group: group, sink: onStderr)
        group.enter()
        process.terminationHandler = { [weak self] proc in
            let exit = Exit(status: proc.terminationStatus, signaled: proc.terminationReason == .uncaughtSignal)
            group.leave()
            group.notify(queue: .main) { self?.finish(exit, onExit) }
            // A grandchild that kept a pipe open must not delay the exit forever.
            DispatchQueue.main.asyncAfter(deadline: .now() + 3) { self?.finish(exit, onExit) }
        }
        do {
            try process.run()
        } catch {
            stdoutPipe.fileHandleForReading.readabilityHandler = nil
            stderrPipe.fileHandleForReading.readabilityHandler = nil
            process.terminationHandler = nil
            throw error
        }
    }

    /// SIGINT (tvcast's clean shutdown: Stop to the TV, ffmpeg killed, exit 0).
    func interrupt() { if process.isRunning { process.interrupt() } }

    /// SIGTERM.
    func terminate() { if process.isRunning { process.terminate() } }

    /// SIGKILL to the child and its direct children (ffmpeg and tvcast-audio run in their own sessions).
    func killTree() {
        guard process.isRunning else { return }
        let parent = pid
        let children = ChildProcess.childPIDs(of: parent)
        for child in children { kill(child, SIGKILL) }
        kill(parent, SIGKILL)
    }

    /// Polls until the process has exited or `timeout` elapsed; true if it exited.
    func waitForExit(timeout: TimeInterval) async -> Bool {
        let deadline = Date().addingTimeInterval(timeout)
        while process.isRunning {
            if Date() >= deadline { return false }
            try? await Task.sleep(nanoseconds: 100_000_000)
        }
        return true
    }

    /// Blocking variant for app termination, where the run loop must not continue.
    func waitForExitBlocking(timeout: TimeInterval) -> Bool {
        let deadline = Date().addingTimeInterval(timeout)
        while process.isRunning {
            if Date() >= deadline { return false }
            usleep(50_000)
        }
        return true
    }

    private func attach(_ pipe: Pipe, group: DispatchGroup, sink: @escaping LineSink) {
        let buffer = LineBuffer()
        group.enter()
        pipe.fileHandleForReading.readabilityHandler = { handle in
            let data = handle.availableData
            if data.isEmpty {
                handle.readabilityHandler = nil
                let (rest, first) = buffer.close()
                guard first else { return }
                if !rest.isEmpty {
                    DispatchQueue.main.async { MainActor.assumeIsolated { sink(rest) } }
                }
                group.leave()
                return
            }
            let lines = buffer.append(data)
            if !lines.isEmpty {
                DispatchQueue.main.async { MainActor.assumeIsolated { sink(lines) } }
            }
        }
    }

    private func finish(_ exit: Exit, _ onExit: @escaping ExitSink) {
        lock.lock()
        let already = finished
        finished = true
        lock.unlock()
        guard !already else { return }
        stdoutPipe.fileHandleForReading.readabilityHandler = nil
        stderrPipe.fileHandleForReading.readabilityHandler = nil
        MainActor.assumeIsolated { onExit(exit) }
    }

    static func childPIDs(of parent: pid_t) -> [pid_t] {
        let estimate = proc_listchildpids(parent, nil, 0)
        guard estimate > 0 else { return [] }
        var pids = [pid_t](repeating: 0, count: Int(estimate) + 16)
        let bytes = Int32(pids.count * MemoryLayout<pid_t>.size)
        let count = pids.withUnsafeMutableBytes { proc_listchildpids(parent, $0.baseAddress, bytes) }
        guard count > 0 else { return [] }
        return pids.prefix(min(Int(count), pids.count)).filter { $0 > 0 }
    }

    /// Capture processes tvcast starts: ffmpeg and the tvcast-audio helper.
    static let captureProcessNames: Set<String> = ["ffmpeg", "tvcast-audio"]

    /// The name of `pid` if it is a live capture process (guards against PID reuse).
    static func captureProcessName(_ pid: pid_t) -> String? {
        var name = [CChar](repeating: 0, count: 256)
        let length = proc_name(pid, &name, UInt32(name.count))
        guard length > 0 else { return nil }
        let string = String(decoding: name.prefix(Int(length)).map { UInt8(bitPattern: $0) }, as: UTF8.self)
        return captureProcessNames.contains(string) ? string : nil
    }

    static func shellQuote(_ s: String) -> String {
        let safe = CharacterSet(charactersIn: "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_./:=,@+%")
        if !s.isEmpty, s.unicodeScalars.allSatisfy({ safe.contains($0) }) { return s }
        return "'" + s.replacingOccurrences(of: "'", with: "'\\''") + "'"
    }
}

/// Accumulates a helper's stdout on the main actor.
@MainActor
final class LineCollector {
    var lines: [String] = []
}

// MARK: - Log

@MainActor
final class LogStore: ObservableObject {
    struct Line: Identifiable, Sendable {
        let id: Int
        let text: String
    }

    static let maxLines = 4000

    /// Published lines; appends are coalesced and land here at most every ~100 ms.
    @Published private(set) var lines: [Line] = []
    private var pending: [Line] = []
    private var flushScheduled = false
    private var nextID = 0

    func append(_ texts: [String]) {
        guard !texts.isEmpty else { return }
        for text in texts {
            pending.append(Line(id: nextID, text: text))
            nextID += 1
        }
        if pending.count > Self.maxLines { pending.removeFirst(pending.count - Self.maxLines) }
        guard !flushScheduled else { return }
        flushScheduled = true
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.1) { [weak self] in
            MainActor.assumeIsolated { self?.flush() }
        }
    }

    func append(_ text: String) { append([text]) }

    /// Moves pending lines into `lines` (in place: one publish per flush).
    func flush() {
        flushScheduled = false
        guard !pending.isEmpty else { return }
        let overflow = lines.count + pending.count - Self.maxLines
        if overflow >= lines.count {
            lines = Array(pending.suffix(Self.maxLines))
        } else {
            if overflow > 0 { lines.removeFirst(overflow) }
            lines.append(contentsOf: pending)
        }
        pending.removeAll(keepingCapacity: true)
    }

    /// A message from the app itself (as opposed to the child's output).
    func note(_ text: String) {
        let stamp = LogStore.timeFormatter.string(from: Date())
        append("[\(stamp)] [TVCast] \(text)")
    }

    func clear() {
        pending.removeAll()
        lines = []
    }

    var text: String { (lines + pending).map(\.text).joined(separator: "\n") }

    private static let timeFormatter: DateFormatter = {
        let f = DateFormatter()
        f.dateFormat = "HH:mm:ss"
        f.locale = Locale(identifier: "en_US_POSIX")
        return f
    }()
}

// MARK: - Controller

@MainActor
final class CastController: ObservableObject {
    static let shared = CastController()

    private enum Keys {
        static let lastTVIP = "lastTVIP"
        static let manualIPs = "manualIPs"
        static let display = "display"
        static let resolution = "resolution"
        static let quality = "quality"
        static let audio = "audio"
        static let verbose = "verbose"
    }

    static let pythonCandidates = ["/usr/bin/python3", "/opt/homebrew/bin/python3", "/usr/local/bin/python3"]

    // TV selection
    @Published private(set) var discovered: [Renderer] = []
    @Published private(set) var manualIPs: [String]
    @Published private(set) var lastUsedIP: String?
    @Published var selectedIP: String?
    @Published var manualIPText = ""
    @Published private(set) var manualIPError: String?
    @Published private(set) var isDiscovering = false
    @Published private(set) var lastDiscoveryCount: Int?

    // Devices / environment
    @Published private(set) var screensInfo: ScreensInfo?
    @Published private(set) var screensProblem: String?
    @Published private(set) var isRefreshingScreens = false
    @Published private(set) var screenPermissionPreflight: Bool

    // Settings (persisted)
    @Published var selectedDisplay: Int { didSet { defaults.set(selectedDisplay, forKey: Keys.display) } }
    @Published var resolution: ResolutionPreset { didSet { defaults.set(resolution.rawValue, forKey: Keys.resolution) } }
    @Published var quality: QualityPreset { didSet { defaults.set(quality.rawValue, forKey: Keys.quality) } }
    @Published var audioEnabled: Bool { didSet { defaults.set(audioEnabled, forKey: Keys.audio) } }
    @Published var verboseLogging: Bool { didSet { defaults.set(verboseLogging, forKey: Keys.verbose) } }

    // Session
    @Published private(set) var phase: CastPhase = .idle
    @Published private(set) var sessionKind: SessionKind = .mirror
    @Published private(set) var isSessionRunning = false
    @Published private(set) var isStopping = false
    @Published private(set) var sessionTVName = ""

    let log = LogStore()

    private let defaults: UserDefaults
    private let scriptURL: URL?
    private let pythonURL: URL?
    private var session: ChildProcess?
    private var auxProcesses: [ObjectIdentifier: ChildProcess] = [:]
    private var stopRequested = false
    private var lastScreensRefresh = Date.distantPast
    private var discoveryProcess: ChildProcess?
    private var discoveryCancelled = false
    /// ffmpeg and tvcast-audio PIDs seen under the session's python, so they can
    /// be killed if python dies without cleaning up (crash/SIGKILL would orphan them).
    private var sessionCapturePIDs: Set<pid_t> = []

    init(defaults: UserDefaults = .standard,
         scriptURL: URL? = Bundle.main.url(forResource: "tvcast", withExtension: "py")) {
        self.defaults = defaults
        self.scriptURL = scriptURL
        self.pythonURL = CastController.pythonCandidates
            .first { FileManager.default.isExecutableFile(atPath: $0) }
            .map { URL(fileURLWithPath: $0) }
        let remembered = defaults.string(forKey: Keys.lastTVIP).flatMap { IPv4.isValid($0) ? $0 : nil }
        lastUsedIP = remembered
        selectedIP = remembered
        manualIPs = (defaults.stringArray(forKey: Keys.manualIPs) ?? []).filter(IPv4.isValid)
        selectedDisplay = defaults.object(forKey: Keys.display) as? Int ?? 0
        resolution = defaults.string(forKey: Keys.resolution).flatMap(ResolutionPreset.init(rawValue:))
            ?? ResolutionPreset.defaultValue
        quality = defaults.string(forKey: Keys.quality).flatMap(QualityPreset.init(rawValue:))
            ?? QualityPreset.defaultValue
        audioEnabled = defaults.bool(forKey: Keys.audio)
        verboseLogging = defaults.bool(forKey: Keys.verbose)
        screenPermissionPreflight = Permissions.hasScreenRecording
    }

    // MARK: Derived state

    var choices: [TVChoice] {
        var result = discovered
            .sorted { $0.name.localizedCaseInsensitiveCompare($1.name) == .orderedAscending }
            .map { TVChoice(ip: $0.ip, name: $0.name, source: .discovered) }
        var seen = Set(result.map(\.ip))
        for ip in manualIPs where !seen.contains(ip) {
            result.append(TVChoice(ip: ip, name: nil, source: .manual))
            seen.insert(ip)
        }
        if let last = lastUsedIP, !seen.contains(last) {
            result.append(TVChoice(ip: last, name: nil, source: .lastUsed))
        }
        return result
    }

    var selectedChoice: TVChoice? {
        guard let ip = selectedIP else { return nil }
        return choices.first { $0.ip == ip }
    }

    var ffmpegMissing: Bool { screensInfo.map { $0.ffmpeg == nil } ?? false }

    var audioAvailable: Bool { screensInfo?.blackhole != nil }

    var screens: [CaptureScreen] { screensInfo?.screens ?? [] }

    /// Capture is impossible for the child processes: ffmpeg lists no screens
    /// (that is how missing Screen Recording permission shows up for tvcast).
    var screenCaptureBlocked: Bool {
        if let info = screensInfo, info.ffmpeg != nil { return info.screens.isEmpty }
        return false
    }

    /// Show the permission banner: the in-process check says no (cached until
    /// relaunch), ffmpeg sees no screens, or the last session failed on it.
    var showPermissionBanner: Bool {
        if screenCaptureBlocked { return true }
        if case .error(let code, _) = phase, code == "screen_permission" { return true }
        return !screenPermissionPreflight
    }

    var isBusy: Bool { isSessionRunning || isStopping }

    var menuBarSymbol: String {
        if isSessionRunning {
            if phase == .playing { return CastController.symbol("tv.badge.wifi", fallback: "tv.fill") }
            return "tv.fill"
        }
        if phase.isError { return CastController.symbol("exclamationmark.tv", fallback: "tv") }
        return "tv"
    }

    var statusText: String {
        if phase == .idle {
            if isDiscovering { return "Searching for TVs…" }
            if let count = lastDiscoveryCount {
                return count == 0 ? "No TV found — enter its IP below" : "Ready"
            }
        }
        return phase.statusText(tvName: sessionTVName, kind: sessionKind)
    }

    /// Why a session of `kind` cannot start right now (nil when it can).
    func startBlocker(for kind: SessionKind) -> String? {
        if pythonURL == nil { return "python3 not found (looked in /usr/bin, /opt/homebrew/bin, /usr/local/bin)" }
        if scriptURL == nil { return "tvcast.py is missing from the app bundle — rebuild the app" }
        if isStopping { return "Stopping…" }
        if selectedChoice == nil { return "Select a TV or enter its IP address" }
        guard let info = screensInfo else { return "Checking ffmpeg and displays…" }
        if info.ffmpeg == nil { return "ffmpeg not found — run: brew install ffmpeg" }
        if kind == .mirror {
            if screenCaptureBlocked { return "Screen Recording permission missing" }
            if !info.screens.contains(where: { $0.display == selectedDisplay }) { return "Select a display" }
        }
        return nil
    }

    // MARK: Lifecycle

    func launch() {
        log.note("TVCast started. python3: \(pythonURL?.path ?? "not found"); script: \(scriptURL?.path ?? "missing")")
        refreshScreens(force: true)
        discover()
    }

    /// Called whenever the popover is shown: re-read displays, ffmpeg, BlackHole, permission.
    func popoverOpened() {
        screenPermissionPreflight = Permissions.hasScreenRecording
        refreshScreens(force: false)
    }

    var hasRunningChildren: Bool {
        (session?.isRunning ?? false) || auxProcesses.values.contains { $0.isRunning }
    }

    /// Graceful shutdown for app quit: stop the session (SIGINT → SIGTERM → SIGKILL)
    /// and end helper processes.
    func shutdown() async {
        if session != nil { stop() }
        let deadline = Date().addingTimeInterval(13)
        while session != nil, Date() < deadline {
            try? await Task.sleep(nanoseconds: 100_000_000)
        }
        let helpers = Array(auxProcesses.values)
        helpers.forEach { $0.terminate() }
        for helper in helpers where !(await helper.waitForExit(timeout: 1.5)) { helper.killTree() }
    }

    /// Last-resort synchronous cleanup from applicationWillTerminate: no child
    /// (and no ffmpeg) may outlive the app.
    func killAllChildrenSynchronously() {
        if let child = session, child.isRunning {
            child.interrupt()
            if !child.waitForExitBlocking(timeout: 5) {
                child.terminate()
                if !child.waitForExitBlocking(timeout: 2) { child.killTree() }
            }
        }
        for helper in auxProcesses.values where helper.isRunning {
            helper.terminate()
            if !helper.waitForExitBlocking(timeout: 1) { helper.killTree() }
        }
    }

    // MARK: TV selection

    func discover() {
        guard !isDiscovering else { return }
        isDiscovering = true
        discoveryCancelled = false
        if !isBusy, phase == .idle || phase == .stopped || phase.isError { phase = .idle }
        discoveryProcess = runHelper(["discover", "--json", "--timeout", "4"], timeout: 20) { [weak self] exit, stdout in
            guard let self else { return }
            self.isDiscovering = false
            self.discoveryProcess = nil
            if self.discoveryCancelled {
                // Cut short by Start: keep the previous list.
                self.discoveryCancelled = false
                return
            }
            let json = stdout.joined(separator: "\n")
            guard let data = json.data(using: .utf8),
                  let found = try? JSONDecoder().decode([Renderer].self, from: data) else {
                self.log.note("discover returned no usable JSON (\(exit.description))")
                self.discovered = []
                self.lastDiscoveryCount = 0
                self.autoSelect()
                return
            }
            self.discovered = found.filter { IPv4.isValid($0.ip) }
            self.lastDiscoveryCount = self.discovered.count
            self.log.note("discover found \(found.count) TV(s)" +
                          (found.isEmpty ? "" : ": " + found.map { "\($0.name) (\($0.ip))" }.joined(separator: ", ")))
            self.autoSelect()
        }
        if discoveryProcess == nil { isDiscovering = false }
    }

    func useManualIP() {
        let ip = manualIPText.trimmingCharacters(in: .whitespacesAndNewlines)
        guard IPv4.isValid(ip) else {
            manualIPError = "Enter an IPv4 address such as 192.168.1.20"
            return
        }
        manualIPError = nil
        if !discovered.contains(where: { $0.ip == ip }), !manualIPs.contains(ip) {
            manualIPs.append(ip)
            defaults.set(manualIPs, forKey: Keys.manualIPs)
        }
        selectedIP = ip
        remember(ip)
        manualIPText = ""
    }

    func clearManualIPError() { manualIPError = nil }

    private func autoSelect() {
        if let ip = selectedIP, choices.contains(where: { $0.ip == ip }) { return }
        selectedIP = choices.first?.ip
    }

    private func remember(_ ip: String) {
        lastUsedIP = ip
        defaults.set(ip, forKey: Keys.lastTVIP)
    }

    // MARK: Devices

    func refreshScreens(force: Bool) {
        guard !isRefreshingScreens else { return }
        if !force, Date().timeIntervalSince(lastScreensRefresh) < 2 { return }
        lastScreensRefresh = Date()
        isRefreshingScreens = true
        let helper = runHelper(["screens", "--json"], timeout: 20) { [weak self] exit, stdout in
            guard let self else { return }
            self.isRefreshingScreens = false
            let json = stdout.joined(separator: "\n")
            guard let data = json.data(using: .utf8),
                  let info = try? JSONDecoder().decode(ScreensInfo.self, from: data) else {
                self.screensProblem = "Could not list displays (\(exit.description)) — see log"
                self.log.note("screens returned no usable JSON (\(exit.description))")
                return
            }
            self.screensProblem = nil
            if info != self.screensInfo {
                self.log.note("screens: ffmpeg \(info.ffmpeg ?? "missing"), " +
                              "\(info.screens.count) screen(s), BlackHole \(info.blackhole == nil ? "no" : "yes")")
            }
            self.screensInfo = info
            if !info.screens.isEmpty, !info.screens.contains(where: { $0.display == self.selectedDisplay }),
               let first = info.screens.first {
                self.selectedDisplay = first.display
            }
        }
        if helper == nil { isRefreshingScreens = false }
    }

    // MARK: Session

    /// argv (after the python3 executable) for a session; exposed for the log.
    func sessionArguments(kind: SessionKind, tvIP: String) -> [String] {
        var args = [scriptURL?.path ?? "tvcast.py", kind.subcommand, "--status", "--tv", tvIP]
        if kind == .mirror { args += ["--display", String(selectedDisplay)] }
        args += ["--res", resolution.rawValue]
        if let bitrate = quality.bitrateArgument { args += ["--bitrate", bitrate] }
        if kind == .mirror, audioEnabled, audioAvailable { args.append("--audio") }
        if verboseLogging { args.append("--verbose") }
        return args
    }

    func start(_ kind: SessionKind) {
        guard session == nil, !isStopping else { return }
        if let blocker = startBlocker(for: kind) {
            log.note("Cannot start: \(blocker)")
            return
        }
        guard let python = pythonURL, let script = scriptURL, let choice = selectedChoice else { return }
        if kind == .mirror {
            screenPermissionPreflight = Permissions.hasScreenRecording
            if !screenPermissionPreflight {
                // ffmpeg inherits TVCast's Screen Recording grant. Without it the
                // capture yields no frames, so ask macOS now: this lists TVCast in
                // System Settings (and shows the prompt the first time).
                log.note("Screen Recording is not granted to TVCast; the cast will fail until it is. " +
                         "Enable TVCast in System Settings ▸ Privacy & Security ▸ Screen Recording, then relaunch.")
                _ = CGRequestScreenCaptureAccess()
            }
            if audioEnabled, audioAvailable {
                // BlackHole is an audio *input*, so tvcast-audio (or ffmpeg, its
                // fallback) needs TVCast's Microphone grant. Ask from the app
                // itself: a child process cannot show the prompt.
                switch AVCaptureDevice.authorizationStatus(for: .audio) {
                case .notDetermined:
                    log.note("Asking macOS for Microphone access (needed to capture BlackHole audio)…")
                    AVCaptureDevice.requestAccess(for: .audio) { granted in
                        Task { @MainActor in
                            let controller = CastController.shared
                            controller.log.note("Microphone access \(granted ? "granted" : "denied")")
                            if granted { controller.start(kind) } else { controller.failMicrophone() }
                        }
                    }
                    return
                case .denied, .restricted:
                    failMicrophone()
                    return
                default:
                    break
                }
            }
        }
        if let discovery = discoveryProcess, discovery.isRunning {
            log.note("Cancelling TV search to start the session")
            discoveryCancelled = true
            discovery.terminate()
        }
        let child = ChildProcess(executable: python,
                                 arguments: sessionArguments(kind: kind, tvIP: choice.ip),
                                 environment: childEnvironment(),
                                 directory: script.deletingLastPathComponent())
        sessionKind = kind
        sessionTVName = choice.displayName
        stopRequested = false
        phase = .searching
        log.note("$ \(child.commandLine)")
        do {
            try child.run(
                onStdout: { [weak self] lines in self?.handleSessionStdout(lines) },
                onStderr: { [weak self] lines in self?.log.append(lines) },
                onExit: { [weak self] exit in self?.handleSessionExit(child, exit) })
        } catch {
            phase = .error(code: "other", detail: "could not run python3: \(error.localizedDescription)")
            log.note("Failed to launch: \(error.localizedDescription)")
            return
        }
        session = child
        isSessionRunning = true
        sessionCapturePIDs = []
        remember(choice.ip)
        Task { [weak self] in
            while let self, self.session === child {
                self.sampleCapturePIDs(of: child)
                try? await Task.sleep(nanoseconds: 2_000_000_000)
            }
        }
    }

    fileprivate func failMicrophone() {
        let message = "Microphone access denied — enable TVCast in Privacy & Security ▸ Microphone, or turn Audio off"
        log.note(message)
        phase = .error(code: "other", detail: message)
    }

    private func sampleCapturePIDs(of child: ChildProcess) {
        guard child.isRunning else { return }
        for pid in ChildProcess.childPIDs(of: child.pid) where ChildProcess.captureProcessName(pid) != nil {
            sessionCapturePIDs.insert(pid)
        }
    }

    /// Kills sampled ffmpeg/tvcast-audio processes that outlived the session's python.
    private func killOrphanedCaptureProcesses() {
        let pids = sessionCapturePIDs
        sessionCapturePIDs = []
        for pid in pids where kill(pid, 0) == 0 {
            guard let name = ChildProcess.captureProcessName(pid) else { continue }
            log.note("Killing orphaned \(name) (pid \(pid))")
            kill(pid, SIGKILL)
        }
    }

    func stop() {
        guard let child = session, !isStopping else { return }
        isStopping = true
        stopRequested = true
        if !phase.isError { phase = .stopping }
        log.note("Stopping (SIGINT)…")
        child.interrupt()
        Task { [weak self] in
            if await child.waitForExit(timeout: 8) { return }
            self?.log.note("tvcast still running 8 s after SIGINT; sending SIGTERM")
            child.terminate()
            if await child.waitForExit(timeout: 3) { return }
            self?.log.note("tvcast still running after SIGTERM; sending SIGKILL")
            child.killTree()
        }
    }

    private func handleSessionStdout(_ lines: [String]) {
        if let child = session { sampleCapturePIDs(of: child) }
        for line in lines {
            log.append(line)
            guard let event = StatusEvent.parse(line: line) else { continue }
            apply(event)
        }
    }

    private func apply(_ event: StatusEvent) {
        switch event.state {
        case "searching": phase = .searching
        case "found":
            let name = event.name ?? (event.detail.isEmpty ? sessionTVName : event.detail)
            sessionTVName = name
            phase = .found(name: name)
        case "starting": phase = .starting
        case "connecting": phase = .connecting(attempt: event.attempt)
        case "waiting_allow": phase = .waitingAllow
        case "playing": phase = .playing
        case "tv_stopped": phase = .tvStopped
        case "stopping":
            if !phase.isError { phase = .stopping }
        case "stopped":
            if !phase.isError { phase = .stopped }
        case "error":
            phase = .error(code: event.code ?? "other", detail: event.detail)
            if event.code == "screen_permission" { refreshScreens(force: true) }
        default:
            log.note("Unknown STATUS state '\(event.state)'")
        }
    }

    private func handleSessionExit(_ child: ChildProcess, _ exit: ChildProcess.Exit) {
        guard session === child else { return }
        session = nil
        isSessionRunning = false
        isStopping = false
        log.note("tvcast ended (\(exit.description))")
        killOrphanedCaptureProcesses()
        if phase.isError {
            // Keep the error reported by tvcast.
        } else if stopRequested || (!exit.signaled && exit.status == 0) {
            phase = .stopped
        } else {
            phase = .error(code: "other", detail: "tvcast exited unexpectedly (\(exit.description))")
        }
        stopRequested = false
        refreshScreens(force: true)
    }

    // MARK: Helpers

    private func childEnvironment() -> [String: String] {
        var env = ProcessInfo.processInfo.environment
        let path = env["PATH"].flatMap { $0.isEmpty ? nil : $0 } ?? "/usr/bin:/bin:/usr/sbin:/sbin"
        env["PATH"] = "/opt/homebrew/bin:/usr/local/bin:" + path
        env["PYTHONUNBUFFERED"] = "1"
        env["PYTHONIOENCODING"] = "utf-8"
        env["PYTHONDONTWRITEBYTECODE"] = "1"
        return env
    }

    /// Runs a short-lived tvcast command (discover/screens), collecting stdout
    /// lines and logging stderr. Returns nil when it could not be started.
    @discardableResult
    private func runHelper(_ arguments: [String], timeout: TimeInterval,
                           completion: @escaping @MainActor (ChildProcess.Exit, [String]) -> Void) -> ChildProcess? {
        guard let python = pythonURL, let script = scriptURL else {
            log.note("Cannot run tvcast \(arguments.first ?? ""): " +
                     (pythonURL == nil ? "python3 not found" : "tvcast.py missing from bundle"))
            return nil
        }
        let child = ChildProcess(executable: python, arguments: [script.path] + arguments,
                                 environment: childEnvironment(), directory: script.deletingLastPathComponent())
        let key = ObjectIdentifier(child)
        let stdout = LineCollector()
        log.note("$ \(child.commandLine)")
        do {
            try child.run(
                onStdout: { lines in stdout.lines.append(contentsOf: lines) },
                onStderr: { [weak self] lines in self?.log.append(lines) },
                onExit: { [weak self] exit in
                    self?.auxProcesses[key] = nil
                    completion(exit, stdout.lines)
                })
        } catch {
            log.note("Failed to run tvcast \(arguments.first ?? ""): \(error.localizedDescription)")
            return nil
        }
        auxProcesses[key] = child
        Task { [weak self] in
            if await child.waitForExit(timeout: timeout) { return }
            self?.log.note("tvcast \(arguments.first ?? "") timed out; terminating it")
            child.terminate()
            if !(await child.waitForExit(timeout: 2)) { child.killTree() }
        }
        return child
    }

    private static func symbol(_ name: String, fallback: String) -> String {
        NSImage(systemSymbolName: name, accessibilityDescription: nil) == nil ? fallback : name
    }
}
