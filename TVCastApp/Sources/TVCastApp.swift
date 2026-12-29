import AppKit
import SwiftUI

@main
struct TVCastApp: App {
    @NSApplicationDelegateAdaptor(AppDelegate.self) private var appDelegate
    @StateObject private var controller = CastController.shared

    var body: some Scene {
        MenuBarExtra {
            ContentView()
                .environmentObject(controller)
        } label: {
            Image(systemName: controller.menuBarSymbol)
                .accessibilityLabel("TVCast")
        }
        .menuBarExtraStyle(.window)
    }
}

@MainActor
final class AppDelegate: NSObject, NSApplicationDelegate {
    private var signalSources: [DispatchSourceSignal] = []
    private var isShuttingDown = false

    func applicationDidFinishLaunching(_ notification: Notification) {
        installTerminationSignalHandler()
        CastController.shared.launch()
    }

    func applicationShouldTerminate(_ sender: NSApplication) -> NSApplication.TerminateReply {
        let controller = CastController.shared
        guard controller.hasRunningChildren else { return .terminateNow }
        if isShuttingDown { return .terminateLater }
        isShuttingDown = true
        Task {
            await controller.shutdown()
            sender.reply(toApplicationShouldTerminate: true)
        }
        return .terminateLater
    }

    func applicationWillTerminate(_ notification: Notification) {
        CastController.shared.killAllChildrenSynchronously()
    }

    /// SIGTERM (`kill`/`pkill`), SIGINT (Ctrl+C when run from a terminal) and
    /// SIGHUP would end the app without applicationShouldTerminate; route them
    /// through a normal quit so the cast is stopped and no ffmpeg is left behind.
    /// Ignoring them here does not affect tvcast: Process resets signal
    /// dispositions to the default in the children it launches (verified:
    /// python sees SIGINT -> default_int_handler, SIGTERM/SIGHUP -> SIG_DFL).
    private func installTerminationSignalHandler() {
        for sig in [SIGTERM, SIGINT, SIGHUP] {
            signal(sig, SIG_IGN)
            let source = DispatchSource.makeSignalSource(signal: sig, queue: .main)
            source.setEventHandler {
                // Not directly: terminate may wait (terminateLater) in a nested run
                // loop, which cannot drain the main queue while this GCD callout runs.
                RunLoop.main.perform {
                    MainActor.assumeIsolated { NSApp.terminate(nil) }
                }
            }
            source.resume()
            signalSources.append(source)
        }
    }
}
