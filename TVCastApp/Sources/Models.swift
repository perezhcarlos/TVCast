import Foundation

// MARK: - JSON from tvcast.py

/// One entry of `tvcast.py discover --json`.
struct Renderer: Codable, Hashable, Identifiable, Sendable {
    let name: String
    let ip: String
    let model: String?
    let manufacturer: String?
    let controlURL: String?
    let location: String?
    let udn: String?

    var id: String { ip }

    enum CodingKeys: String, CodingKey {
        case name, ip, model, manufacturer, location, udn
        case controlURL = "control_url"
    }

    /// Tolerates missing/null fields; a renderer without a valid IP is dropped later.
    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        let ip = ((try? c.decodeIfPresent(String.self, forKey: .ip)) ?? nil) ?? ""
        let name = ((try? c.decodeIfPresent(String.self, forKey: .name)) ?? nil) ?? ""
        self.ip = ip
        self.name = name.isEmpty ? ip : name
        model = (try? c.decodeIfPresent(String.self, forKey: .model)) ?? nil
        manufacturer = (try? c.decodeIfPresent(String.self, forKey: .manufacturer)) ?? nil
        controlURL = (try? c.decodeIfPresent(String.self, forKey: .controlURL)) ?? nil
        location = (try? c.decodeIfPresent(String.self, forKey: .location)) ?? nil
        udn = (try? c.decodeIfPresent(String.self, forKey: .udn)) ?? nil
    }
}

/// A capture screen from `tvcast.py screens --json`.
struct CaptureScreen: Codable, Hashable, Identifiable, Sendable {
    let display: Int
    let index: Int
    let name: String

    var id: Int { display }
}

/// An audio input device from `tvcast.py screens --json`.
struct AudioDevice: Codable, Hashable, Sendable {
    let index: Int
    let name: String
}

/// `tvcast.py screens --json`.
struct ScreensInfo: Codable, Equatable, Sendable {
    let ffmpeg: String?
    let screens: [CaptureScreen]
    let audio: [AudioDevice]
    let blackhole: AudioDevice?

    enum CodingKeys: String, CodingKey {
        case ffmpeg, screens, audio, blackhole
    }

    init(ffmpeg: String?, screens: [CaptureScreen], audio: [AudioDevice], blackhole: AudioDevice?) {
        self.ffmpeg = ffmpeg
        self.screens = screens
        self.audio = audio
        self.blackhole = blackhole
    }

    /// Tolerates missing/null fields (absent arrays become empty).
    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        ffmpeg = (try? c.decodeIfPresent(String.self, forKey: .ffmpeg)) ?? nil
        screens = ((try? c.decodeIfPresent([CaptureScreen].self, forKey: .screens)) ?? nil) ?? []
        audio = ((try? c.decodeIfPresent([AudioDevice].self, forKey: .audio)) ?? nil) ?? []
        blackhole = (try? c.decodeIfPresent(AudioDevice.self, forKey: .blackhole)) ?? nil
    }
}

/// One `STATUS {json}` line from `start --status` / `test --status`.
struct StatusEvent: Decodable, Equatable, Sendable {
    let state: String
    let detail: String
    let ts: Double?
    let name: String?
    let ip: String?
    let url: String?
    let attempt: String?
    let proto: String?
    let code: String?

    enum CodingKeys: String, CodingKey {
        case state, detail, ts, name, ip, url, attempt, code
        case proto = "protocol"
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        state = try c.decode(String.self, forKey: .state)
        detail = (try? c.decodeIfPresent(String.self, forKey: .detail)) ?? ""
        ts = try? c.decodeIfPresent(Double.self, forKey: .ts)
        name = try? c.decodeIfPresent(String.self, forKey: .name)
        ip = try? c.decodeIfPresent(String.self, forKey: .ip)
        url = try? c.decodeIfPresent(String.self, forKey: .url)
        attempt = StatusEvent.flexibleString(c, .attempt)
        proto = StatusEvent.flexibleString(c, .proto)
        code = try? c.decodeIfPresent(String.self, forKey: .code)
    }

    /// Accepts a string or a number (the CLI sends labels such as "a").
    private static func flexibleString(_ c: KeyedDecodingContainer<CodingKeys>, _ key: CodingKeys) -> String? {
        if let s = try? c.decodeIfPresent(String.self, forKey: key) { return s }
        if let i = try? c.decodeIfPresent(Int.self, forKey: key) { return String(i) }
        return nil
    }

    static let prefix = "STATUS "

    /// Parses a stdout line; nil when it is not a well-formed STATUS line.
    static func parse(line: String) -> StatusEvent? {
        guard line.hasPrefix(prefix) else { return nil }
        let json = line.dropFirst(prefix.count)
        guard let data = json.data(using: .utf8) else { return nil }
        return try? JSONDecoder().decode(StatusEvent.self, from: data)
    }
}

// MARK: - Presets

enum ResolutionPreset: String, CaseIterable, Identifiable, Sendable {
    case p720 = "1280x720"
    case p1080 = "1920x1080"
    case p1440 = "2560x1440"
    case p2160 = "3840x2160"

    static let defaultValue: ResolutionPreset = .p1080

    var id: String { rawValue }

    var title: String {
        switch self {
        case .p720: return "720p (1280×720)"
        case .p1080: return "1080p (1920×1080) — Recommended"
        case .p1440: return "1440p (2560×1440) — newer TVs only"
        case .p2160: return "4K (3840×2160) — newer TVs only"
        }
    }
}

enum QualityPreset: String, CaseIterable, Identifiable, Sendable {
    case auto
    case low = "3M"
    case medium = "6M"
    case high = "10M"
    case veryHigh = "16M"

    static let defaultValue: QualityPreset = .auto

    var id: String { rawValue }

    /// Value for `--bitrate`; nil means "omit the flag" (bitrate follows resolution).
    var bitrateArgument: String? { self == .auto ? nil : rawValue }

    var title: String {
        switch self {
        case .auto: return "Auto (recommended)"
        case .low: return "Low — 3 Mbit/s"
        case .medium: return "Medium — 6 Mbit/s"
        case .high: return "High — 10 Mbit/s"
        case .veryHigh: return "Very high — 16 Mbit/s"
        }
    }
}

// MARK: - Session state

enum SessionKind: Sendable {
    case mirror
    case testPattern

    var subcommand: String { self == .mirror ? "start" : "test" }
}

/// What the UI shows; driven by STATUS lines and process lifecycle.
enum CastPhase: Equatable, Sendable {
    case idle
    case searching
    case found(name: String)
    case starting
    case connecting(attempt: String?)
    case waitingAllow
    case playing
    case tvStopped
    case stopping
    case stopped
    case error(code: String, detail: String)

    enum Tint { case gray, orange, green, red }

    var tint: Tint {
        switch self {
        case .idle, .stopped: return .gray
        case .playing: return .green
        case .error: return .red
        case .searching, .found, .starting, .connecting, .waitingAllow, .tvStopped, .stopping: return .orange
        }
    }

    var isError: Bool {
        if case .error = self { return true }
        return false
    }

    /// One-line, user-facing description. `tvName` is used for "Mirroring to …".
    func statusText(tvName: String, kind: SessionKind) -> String {
        switch self {
        case .idle: return "Ready"
        case .searching: return "Searching for TVs…"
        case .found(let name): return "Found \(name)"
        case .starting: return kind == .mirror ? "Starting encoder…" : "Starting test pattern…"
        case .connecting(let attempt):
            if let attempt, !attempt.isEmpty { return "Connecting to TV (attempt \(attempt))…" }
            return "Connecting to TV…"
        case .waitingAllow: return "Accept \u{201C}Allow\u{201D} on your TV"
        case .playing:
            return kind == .mirror ? "Mirroring to \(tvName)" : "Showing test pattern on \(tvName)"
        case .tvStopped: return "TV stopped playback"
        case .stopping: return "Stopping…"
        case .stopped: return "Stopped"
        case .error(let code, let detail): return CastPhase.friendlyError(code: code, detail: detail)
        }
    }

    static func friendlyError(code: String, detail: String) -> String {
        switch code {
        case "ffmpeg_missing": return "Error: ffmpeg not found — run: brew install ffmpeg"
        case "screen_permission": return "Error: Screen Recording permission needed"
        case "no_renderer": return "Error: TV not found — check Wi-Fi/Allow"
        case "blackhole_missing": return "Error: BlackHole not found — install it or turn off Audio"
        case "rejected": return "Error: TV rejected the stream"
        case "soap": return "Error: TV not responding"
        case "ffmpeg_exit": return detail.isEmpty ? "Error: encoder stopped" : "Error: encoder stopped — \(detail)"
        default: return detail.isEmpty ? "Error: unknown problem" : "Error: \(detail)"
        }
    }
}

/// An entry of the TV picker.
struct TVChoice: Identifiable, Hashable, Sendable {
    enum Source: Sendable { case discovered, manual, lastUsed }

    let ip: String
    let name: String?
    let source: Source

    var id: String { ip }

    var title: String {
        switch source {
        case .discovered: return "\(name ?? ip) — \(ip)"
        case .manual: return "Manual: \(ip)"
        case .lastUsed: return "Last used: \(ip)"
        }
    }

    /// Short name for status messages.
    var displayName: String { name ?? ip }
}

enum IPv4 {
    /// True for a dotted-quad IPv4 address such as 10.3.110.173.
    static func isValid(_ s: String) -> Bool {
        var addr = in_addr()
        return s.withCString { inet_pton(AF_INET, $0, &addr) } == 1
    }
}
