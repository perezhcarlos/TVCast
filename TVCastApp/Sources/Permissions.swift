import AppKit
import CoreGraphics
import Foundation

@MainActor
enum Permissions {
    static let screenRecordingSettingsURL =
        URL(string: "x-apple.systempreferences:com.apple.preference.security?Privacy_ScreenCapture")

    /// In-process Screen Recording check. macOS caches the answer for the life of
    /// the process, so a grant only shows up here after a relaunch.
    static var hasScreenRecording: Bool { CGPreflightScreenCaptureAccess() }

    /// Shows the system prompt (first time only) and opens the Settings pane.
    static func requestScreenRecording() {
        _ = CGRequestScreenCaptureAccess()
        if let url = screenRecordingSettingsURL { NSWorkspace.shared.open(url) }
    }

    /// Starts a detached shell that waits for this process to exit and then opens
    /// the app bundle again, then quits (which also stops any running cast).
    static func relaunch() {
        let script = "while /bin/kill -0 \"$1\" 2>/dev/null; do /bin/sleep 0.2; done; /usr/bin/open \"$2\""
        let helper = Process()
        helper.executableURL = URL(fileURLWithPath: "/bin/sh")
        helper.arguments = ["-c", script, "tvcast-relaunch",
                            String(ProcessInfo.processInfo.processIdentifier), Bundle.main.bundlePath]
        helper.standardInput = FileHandle.nullDevice
        helper.standardOutput = FileHandle.nullDevice
        helper.standardError = FileHandle.nullDevice
        do {
            try helper.run()
        } catch {
            CastController.shared.log.note("Relaunch failed: \(error.localizedDescription)")
            return
        }
        NSApp.terminate(nil)
    }

    static func copyToPasteboard(_ text: String) {
        NSPasteboard.general.clearContents()
        NSPasteboard.general.setString(text, forType: .string)
    }

    static func activateApp() {
        if #available(macOS 14.0, *) {
            NSApp.activate()
        } else {
            NSApp.activate(ignoringOtherApps: true)
        }
    }
}
