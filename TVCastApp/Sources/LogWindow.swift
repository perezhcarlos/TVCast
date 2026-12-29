import AppKit
import SwiftUI

/// Owns the single "TVCast Log" window (created on first use, kept when closed).
@MainActor
final class LogWindowController {
    static let shared = LogWindowController()

    private(set) var window: NSWindow?

    func show(log: LogStore) {
        let window = self.window ?? makeWindow(log: log)
        self.window = window
        Permissions.activateApp()
        window.makeKeyAndOrderFront(nil)
    }

    private func makeWindow(log: LogStore) -> NSWindow {
        let window = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 760, height: 460),
                              styleMask: [.titled, .closable, .miniaturizable, .resizable],
                              backing: .buffered, defer: false)
        window.title = "TVCast Log"
        window.isReleasedWhenClosed = false
        window.minSize = NSSize(width: 420, height: 240)
        window.contentView = NSHostingView(rootView: LogView(log: log))
        window.center()
        window.setFrameAutosaveName("TVCastLogWindow")
        return window
    }
}

struct LogView: View {
    @ObservedObject var log: LogStore

    var body: some View {
        VStack(spacing: 0) {
            ScrollViewReader { proxy in
                ScrollView([.vertical, .horizontal]) {
                    LazyVStack(alignment: .leading, spacing: 1) {
                        ForEach(log.lines) { line in
                            Text(line.text.isEmpty ? " " : line.text)
                                .font(.system(size: 11, design: .monospaced))
                                .textSelection(.enabled)
                                .fixedSize(horizontal: true, vertical: false)
                                .id(line.id)
                        }
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(8)
                }
                .background(Color(nsColor: .textBackgroundColor))
                .onChange(of: log.lines.last?.id) { lastID in
                    if let lastID { proxy.scrollTo(lastID, anchor: .bottomLeading) }
                }
                .onAppear {
                    if let lastID = log.lines.last?.id { proxy.scrollTo(lastID, anchor: .bottomLeading) }
                }
            }
            Divider()
            HStack {
                Text("\(log.lines.count) lines")
                    .font(.caption)
                    .foregroundStyle(.secondary)
                Spacer()
                Button("Copy") { Permissions.copyToPasteboard(log.text) }
                    .disabled(log.lines.isEmpty)
                Button("Clear") { log.clear() }
                    .disabled(log.lines.isEmpty)
            }
            .padding(8)
        }
        .frame(minWidth: 420, minHeight: 240)
    }
}
