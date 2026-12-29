// tvcast-audio: captures an audio input device (BlackHole by default) with
// AVAudioEngine and writes interleaved float32 little-endian stereo 48 kHz PCM
// to stdout, for ffmpeg to read as `-f f32le -ar 48000 -ac 2 -i pipe:0`.
//
// ffmpeg's avfoundation audio input drops ~1 in 8 of BlackHole's 10.67 ms
// buffers; AVAudioEngine delivers every sample. Timeline: the first buffer is
// preceded by round((hostTime - epoch) * 48000) zero frames, so sample k of
// the output was captured at mach uptime `epoch + k / 48000` - the same clock
// as avfoundation's video PTS. Sample-time gaps are filled with zeros.
//
// Usage: tvcast-audio [--device NAME_SUBSTRING] [--epoch SECONDS]
// Exit codes: 0 stopped (signal, stdout closed, parent gone), 1 bad arguments,
// 2 device not found, 3 microphone permission denied, 4 audio engine failure.

import AVFoundation
import CoreAudio
import Foundation

let outputRate = 48000.0
let outputChannels: AVAudioChannelCount = 2
let bytesPerFrame = Int(outputChannels) * MemoryLayout<Float32>.size
let maxQueuedFrames = Int(outputRate) * 10         // 10 s of backlog (ffmpeg not reading) before dropping

func note(_ message: String) {
    FileHandle.standardError.write(Data(("tvcast-audio: " + message + "\n").utf8))
}

func fail(_ message: String, code: Int32) -> Never {
    note("error: " + message)
    exit(code)
}

// MARK: - Arguments

struct Options {
    var device = "BlackHole"
    var epoch: Double?
}

func parseOptions() -> Options {
    var opts = Options()
    var args = CommandLine.arguments.dropFirst().makeIterator()
    while let arg = args.next() {
        switch arg {
        case "--device":
            guard let value = args.next(), !value.isEmpty else { fail("--device needs a name", code: 1) }
            opts.device = value
        case "--epoch":
            guard let value = args.next(), let secs = Double(value), secs >= 0 else {
                fail("--epoch needs seconds on the mach uptime clock", code: 1)
            }
            opts.epoch = secs
        case "-h", "--help":
            print("usage: tvcast-audio [--device NAME_SUBSTRING] [--epoch SECONDS]")
            exit(0)
        default:
            fail("unknown argument '\(arg)'", code: 1)
        }
    }
    return opts
}

// MARK: - CoreAudio device lookup

func propertyAddress(_ selector: AudioObjectPropertySelector,
                     _ scope: AudioObjectPropertyScope = kAudioObjectPropertyScopeGlobal) -> AudioObjectPropertyAddress {
    AudioObjectPropertyAddress(mSelector: selector, mScope: scope, mElement: kAudioObjectPropertyElementMain)
}

func deviceName(_ id: AudioDeviceID) -> String {
    var addr = propertyAddress(kAudioObjectPropertyName)
    var name: Unmanaged<CFString>?
    var size = UInt32(MemoryLayout<Unmanaged<CFString>?>.size)
    guard AudioObjectGetPropertyData(id, &addr, 0, nil, &size, &name) == noErr, let cf = name else { return "" }
    return cf.takeRetainedValue() as String
}

func hasInput(_ id: AudioDeviceID) -> Bool {
    var addr = propertyAddress(kAudioDevicePropertyStreams, kAudioObjectPropertyScopeInput)
    var size: UInt32 = 0
    return AudioObjectGetPropertyDataSize(id, &addr, 0, nil, &size) == noErr && size > 0
}

/// Input devices as (id, name).
func inputDevices() -> [(AudioDeviceID, String)] {
    var addr = propertyAddress(kAudioHardwarePropertyDevices)
    let system = AudioObjectID(kAudioObjectSystemObject)
    var size: UInt32 = 0
    guard AudioObjectGetPropertyDataSize(system, &addr, 0, nil, &size) == noErr, size > 0 else { return [] }
    var ids = [AudioDeviceID](repeating: 0, count: Int(size) / MemoryLayout<AudioDeviceID>.size)
    guard AudioObjectGetPropertyData(system, &addr, 0, nil, &size, &ids) == noErr else { return [] }
    return ids.filter(hasInput).map { ($0, deviceName($0)) }
}

// MARK: - Microphone permission

func ensureMicrophoneAccess() {
    switch AVCaptureDevice.authorizationStatus(for: .audio) {
    case .authorized:
        return
    case .notDetermined:
        let done = DispatchSemaphore(value: 0)
        let result = GrantBox()
        AVCaptureDevice.requestAccess(for: .audio) { @Sendable granted in
            result.set(granted)
            done.signal()
        }
        if done.wait(timeout: .now() + 120) == .success, result.get() { return }
    default:
        break
    }
    fail("microphone access is denied, so the audio device can only be read as silence. Allow it in "
         + "System Settings > Privacy & Security > Microphone for the app running tvcast (Terminal or TVCast).",
         code: 3)
}

final class GrantBox: @unchecked Sendable {
    private let lock = NSLock()
    private var granted = false
    func set(_ value: Bool) { lock.lock(); granted = value; lock.unlock() }
    func get() -> Bool { lock.lock(); defer { lock.unlock() }; return granted }
}

// MARK: - Capture pipeline

/// Shared between the tap callback (producer), the writer thread (consumer)
/// and the main thread (lifecycle). All mutable state is guarded by `cond`.
final class Pump: @unchecked Sendable {
    private let cond = NSCondition()
    private var queue: [Data] = []
    private var queuedFrames = 0
    private var stopReason: String?
    private var exitCode: Int32 = 0

    // Tap-thread state (only the tap callback touches these).
    private let converter: AVAudioConverter
    private let outFormat: AVAudioFormat
    private let inRate: Double
    private let epoch: Double?
    private var expectedSampleTime: Int64?

    // Counters (guarded by `cond`).
    private var framesWritten: Int64 = 0
    private var discontinuities = 0
    private var zeroFramesInserted: Int64 = 0
    private var droppedFrames: Int64 = 0

    init(inFormat: AVAudioFormat, epoch: Double?) throws {
        guard let out = AVAudioFormat(commonFormat: .pcmFormatFloat32, sampleRate: outputRate,
                                      channels: outputChannels, interleaved: true),
              let conv = AVAudioConverter(from: inFormat, to: out) else {
            throw PumpError.converter("\(inFormat)")
        }
        if inFormat.channelCount == 1 { conv.channelMap = [0, 0] }    // mono: same signal on both sides
        outFormat = out
        converter = conv
        inRate = inFormat.sampleRate
        self.epoch = epoch
    }

    enum PumpError: Error { case converter(String) }

    // Producer: AVAudioEngine tap thread. Never blocks on the writer.
    func process(_ buffer: AVAudioPCMBuffer, at when: AVAudioTime) {
        var leading = 0
        if expectedSampleTime == nil {
            if let epoch = epoch, when.isHostTimeValid {
                let offset = AVAudioTime.seconds(forHostTime: when.hostTime) - epoch
                leading = max(0, Int((offset * outputRate).rounded()))
                note(String(format: "first buffer %.1f ms after epoch: %d frames of leading silence",
                            offset * 1000, leading))
            }
        } else if when.isSampleTimeValid, let expected = expectedSampleTime {
            let gap = Int64(when.sampleTime) - expected
            if gap != 0 {
                let zeros = gap > 0 ? Int((Double(gap) * outputRate / inRate).rounded()) : 0
                leading = zeros
                cond.lock()
                discontinuities += 1
                zeroFramesInserted += Int64(zeros)
                let count = discontinuities
                cond.unlock()
                if count <= 20 || count % 100 == 0 {
                    note("discontinuity #\(count) at sample time \(Int64(when.sampleTime)): "
                         + "\(gap) frames, inserted \(zeros) zero frames")
                }
            }
        }
        if when.isSampleTimeValid {
            expectedSampleTime = Int64(when.sampleTime) + Int64(buffer.frameLength)
        }
        if leading > 0 { enqueueSilence(leading) }
        if let pcm = convert(buffer) { enqueue(pcm, frames: pcm.count / bytesPerFrame) }
    }

    /// Queues up to the backlog limit of zero frames; the rest counts as dropped
    /// (so a bogus epoch cannot allocate gigabytes).
    private func enqueueSilence(_ frames: Int) {
        cond.lock()
        let fit = max(0, min(frames, maxQueuedFrames - queuedFrames))
        droppedFrames += Int64(frames - fit)
        cond.unlock()
        if fit > 0 { enqueue(Data(count: fit * bytesPerFrame), frames: fit) }
    }

    private func convert(_ buffer: AVAudioPCMBuffer) -> Data? {
        let capacity = AVAudioFrameCount((Double(buffer.frameLength) * outputRate / inRate).rounded(.up)) + 64
        guard let out = AVAudioPCMBuffer(pcmFormat: outFormat, frameCapacity: capacity) else { return nil }
        let feed = FeedOnce(buffer)
        var error: NSError?
        let status = converter.convert(to: out, error: &error) { @Sendable _, inputStatus in feed.next(inputStatus) }
        if status == .error {
            note("conversion failed: \(error?.localizedDescription ?? "unknown error")")
            return nil
        }
        guard out.frameLength > 0, let data = out.floatChannelData else { return nil }
        return Data(bytes: data[0], count: Int(out.frameLength) * bytesPerFrame)
    }

    private func enqueue(_ data: Data, frames: Int) {
        cond.lock()
        defer { cond.unlock() }
        guard stopReason == nil else { return }
        if queuedFrames + frames > maxQueuedFrames {
            droppedFrames += Int64(frames)
            return
        }
        queue.append(data)
        queuedFrames += frames
        cond.signal()
    }

    // Consumer: dedicated writer thread doing blocking writes to stdout.
    func writerLoop() {
        while true {
            cond.lock()
            while queue.isEmpty && stopReason == nil { cond.wait() }
            if stopReason != nil { cond.unlock(); return }
            let chunk = queue.removeFirst()
            queuedFrames -= chunk.count / bytesPerFrame
            cond.unlock()
            if !writeAll(chunk) {
                stop("stdout closed", code: 0)
                return
            }
            cond.lock()
            framesWritten += Int64(chunk.count / bytesPerFrame)
            cond.unlock()
        }
    }

    private func writeAll(_ data: Data) -> Bool {
        data.withUnsafeBytes { raw -> Bool in
            guard var p = raw.baseAddress else { return true }
            var left = raw.count
            while left > 0 {
                let n = write(STDOUT_FILENO, p, left)
                if n < 0 {
                    if errno == EINTR { continue }
                    return false
                }
                p += n
                left -= n
            }
            return true
        }
    }

    /// First caller wins; later reasons are ignored.
    func stop(_ reason: String, code: Int32) {
        cond.lock()
        if stopReason == nil {
            stopReason = reason
            exitCode = code
        }
        cond.broadcast()
        cond.unlock()
    }

    /// Blocks the main thread until stop() is called or the parent process dies.
    func waitForStop(originalParent: pid_t) -> (String, Int32) {
        cond.lock()
        defer { cond.unlock() }
        while stopReason == nil {
            if getppid() != originalParent {
                stopReason = "parent process exited"
                cond.broadcast()
                break
            }
            _ = cond.wait(until: Date().addingTimeInterval(0.5))
        }
        return (stopReason ?? "", exitCode)
    }

    func summary() -> String {
        cond.lock()
        defer { cond.unlock() }
        return "\(framesWritten) frames written (\(String(format: "%.1f", Double(framesWritten) / outputRate)) s), "
            + "\(discontinuities) discontinuities (\(zeroFramesInserted) zero frames inserted), "
            + "\(droppedFrames) frames dropped (writer backlog)"
    }
}

/// Hands one tap buffer to AVAudioConverter, then reports "no data now" so the
/// converter keeps its resampler state for the next buffer.
final class FeedOnce: @unchecked Sendable {
    private var buffer: AVAudioPCMBuffer?
    init(_ buffer: AVAudioPCMBuffer) { self.buffer = buffer }
    func next(_ status: UnsafeMutablePointer<AVAudioConverterInputStatus>) -> AVAudioBuffer? {
        guard let b = buffer else {
            status.pointee = .noDataNow
            return nil
        }
        buffer = nil
        status.pointee = .haveData
        return b
    }
}

// MARK: - Main

signal(SIGPIPE, SIG_IGN)
let options = parseOptions()
let parentAtStart = getppid()

let matches = inputDevices().filter { $0.1.localizedCaseInsensitiveContains(options.device) }
guard var device = matches.first else {
    let available = inputDevices().map { "'\($0.1)'" }.joined(separator: ", ")
    fail("no audio input device matching '\(options.device)' (available: \(available.isEmpty ? "none" : available)). "
         + "Install BlackHole with: brew install blackhole-2ch", code: 2)
}
ensureMicrophoneAccess()

let engine = AVAudioEngine()
let input = engine.inputNode
guard let unit = input.audioUnit else { fail("the audio engine has no input unit", code: 4) }
let setStatus = AudioUnitSetProperty(unit, kAudioOutputUnitProperty_CurrentDevice, kAudioUnitScope_Global, 0,
                                     &device.0, UInt32(MemoryLayout<AudioDeviceID>.size))
guard setStatus == noErr else { fail("could not select '\(device.1)' (OSStatus \(setStatus))", code: 4) }
let inFormat = input.inputFormat(forBus: 0)
guard inFormat.sampleRate > 0, inFormat.channelCount > 0 else {
    fail("'\(device.1)' reports no usable input format (\(inFormat))", code: 4)
}

let pump: Pump
do {
    pump = try Pump(inFormat: inFormat, epoch: options.epoch)
} catch {
    fail("cannot convert \(inFormat) to f32le stereo \(Int(outputRate)) Hz", code: 4)
}

let stopQueue = DispatchQueue(label: "tvcast-audio.signals")
var signalSources: [DispatchSourceSignal] = []
for sig in [SIGTERM, SIGINT] {
    signal(sig, SIG_IGN)
    let source = DispatchSource.makeSignalSource(signal: sig, queue: stopQueue)
    source.setEventHandler { @Sendable in pump.stop(sig == SIGTERM ? "SIGTERM" : "SIGINT", code: 0) }
    source.resume()
    signalSources.append(source)
}

let writer = Thread { @Sendable in pump.writerLoop() }
writer.name = "tvcast-audio.writer"
writer.start()

// Explicitly @Sendable: in Swift 6 an unannotated top-level closure is main-actor
// isolated and traps when AVAudioEngine calls it from its tap thread.
input.installTap(onBus: 0, bufferSize: 512, format: inFormat) { @Sendable buffer, when in
    pump.process(buffer, at: when)
}
do {
    try engine.start()
} catch {
    fail("could not start audio capture from '\(device.1)': \(error.localizedDescription)", code: 4)
}
note("capturing '\(device.1)' (\(Int(inFormat.sampleRate)) Hz, \(inFormat.channelCount) ch) "
     + "-> f32le stereo \(Int(outputRate)) Hz on stdout")

let (reason, code) = pump.waitForStop(originalParent: parentAtStart)
input.removeTap(onBus: 0)
engine.stop()
note("stopped (\(reason)): " + pump.summary())
exit(code)
