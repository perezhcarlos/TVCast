import AppKit
import SwiftUI

struct ContentView: View {
    @EnvironmentObject private var controller: CastController

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            header
            banners
            Divider()
            tvSection
            displaySection
            resolutionSection
            qualitySection
            audioSection
            Divider()
            startStopSection
            Divider()
            footer
        }
        .padding(14)
        .frame(width: 340)
        .onAppear { controller.popoverOpened() }
        .onReceive(NotificationCenter.default.publisher(for: NSWindow.didBecomeKeyNotification)) { note in
            // The MenuBarExtra panel becomes key each time it is shown.
            guard let window = note.object as? NSWindow,
                  window !== LogWindowController.shared.window else { return }
            controller.popoverOpened()
        }
    }

    // MARK: Header

    private var header: some View {
        HStack(spacing: 8) {
            Image(systemName: "tv")
                .font(.title3)
                .foregroundStyle(.secondary)
            Text("TVCast")
                .font(.headline)
            Spacer()
            Circle()
                .fill(dotColor)
                .frame(width: 9, height: 9)
                .accessibilityHidden(true)
            Text(shortState)
                .font(.caption)
                .foregroundStyle(.secondary)
        }
    }

    private var dotColor: Color {
        switch controller.phase.tint {
        case .gray: return .gray
        case .orange: return .orange
        case .green: return .green
        case .red: return .red
        }
    }

    private var shortState: String {
        switch controller.phase.tint {
        case .gray: return controller.isDiscovering ? "Searching" : "Idle"
        case .orange:
            switch controller.phase {
            case .stopping: return "Stopping"
            case .tvStopped: return "TV stopped"
            default: return "Connecting"
            }
        case .green: return controller.sessionKind == .mirror ? "Mirroring" : "Test pattern"
        case .red: return "Error"
        }
    }

    // MARK: Banners

    @ViewBuilder
    private var banners: some View {
        if controller.ffmpegMissing {
            Banner(systemImage: "exclamationmark.triangle.fill", tint: .orange,
                   title: "Install ffmpeg: brew install ffmpeg") {
                Button("Copy") { Permissions.copyToPasteboard("brew install ffmpeg") }
                    .controlSize(.small)
            }
        }
        if controller.showPermissionBanner {
            Banner(systemImage: "lock.shield.fill", tint: .orange,
                   title: "Screen Recording permission is required",
                   message: "After granting it in System Settings, relaunch TVCast — macOS only "
                       + "reports the change to a freshly started app.") {
                HStack {
                    Button("Grant Screen Recording…") { Permissions.requestScreenRecording() }
                    Button("Relaunch") { Permissions.relaunch() }
                }
                .controlSize(.small)
            }
        }
        if let problem = controller.screensProblem {
            Banner(systemImage: "exclamationmark.circle", tint: .secondary, title: problem) { EmptyView() }
        }
    }

    // MARK: TV

    private var tvSection: some View {
        SectionBlock(title: "TV") {
            HStack(spacing: 6) {
                Picker("TV", selection: $controller.selectedIP) {
                    if controller.choices.isEmpty {
                        Text(controller.isDiscovering ? "Searching…" : "No TV found").tag(String?.none)
                    } else if controller.selectedIP == nil {
                        Text("Choose a TV").tag(String?.none)
                    }
                    ForEach(controller.choices) { choice in
                        Text(choice.title).tag(Optional(choice.ip))
                    }
                }
                .labelsHidden()
                .frame(maxWidth: .infinity)

                Button {
                    controller.discover()
                } label: {
                    if controller.isDiscovering {
                        ProgressView().controlSize(.small).frame(width: 16, height: 16)
                    } else {
                        Image(systemName: "arrow.clockwise").frame(width: 16, height: 16)
                    }
                }
                .disabled(controller.isDiscovering || controller.isBusy)
                .help("Search the network for TVs")
            }
            HStack(spacing: 6) {
                TextField("or enter IP…", text: $controller.manualIPText)
                    .textFieldStyle(.roundedBorder)
                    .onSubmit { controller.useManualIP() }
                    .onChange(of: controller.manualIPText) { _ in controller.clearManualIPError() }
                Button("Use") { controller.useManualIP() }
                    .disabled(controller.manualIPText.trimmingCharacters(in: .whitespaces).isEmpty)
            }
            if let error = controller.manualIPError {
                Text(error).font(.caption).foregroundStyle(.red)
            }
        }
        .disabled(controller.isBusy)
    }

    // MARK: Display / resolution / quality / audio

    private var displaySection: some View {
        SectionBlock(title: "Display") {
            Picker("Display", selection: $controller.selectedDisplay) {
                if controller.screens.isEmpty {
                    Text(controller.screensInfo == nil ? "Checking…" : "No display available")
                        .tag(controller.selectedDisplay)
                }
                ForEach(controller.screens) { screen in
                    Text("Display \(screen.display)").tag(screen.display)
                }
            }
            .labelsHidden()
            .disabled(controller.screens.isEmpty)
        }
        .disabled(controller.isBusy)
    }

    private var resolutionSection: some View {
        SectionBlock(title: "Resolution") {
            Picker("Resolution", selection: $controller.resolution) {
                ForEach(ResolutionPreset.allCases) { preset in
                    Text(preset.title).tag(preset)
                }
            }
            .labelsHidden()
        }
        .disabled(controller.isBusy)
    }

    private var qualitySection: some View {
        SectionBlock(title: "Quality") {
            Picker("Quality", selection: $controller.quality) {
                ForEach(QualityPreset.allCases) { preset in
                    Text(preset.title).tag(preset)
                }
            }
            .labelsHidden()
        }
        .disabled(controller.isBusy)
    }

    private var audioSection: some View {
        SectionBlock(title: "Audio") {
            Toggle("Send Mac audio to the TV", isOn: audioBinding)
                .disabled(!controller.audioAvailable || controller.isBusy)
            if !controller.audioAvailable {
                Text("Install BlackHole for audio (brew install blackhole-2ch)")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
        }
    }

    /// Shows "off" whenever BlackHole is missing, without forgetting the preference.
    private var audioBinding: Binding<Bool> {
        Binding(get: { controller.audioEnabled && controller.audioAvailable },
                set: { controller.audioEnabled = $0 })
    }

    // MARK: Start / stop

    private var startStopSection: some View {
        let running = controller.isSessionRunning
        let blocker = running ? nil : controller.startBlocker(for: .mirror)
        return VStack(alignment: .leading, spacing: 8) {
            Button {
                if running { controller.stop() } else { controller.start(.mirror) }
            } label: {
                Label(running ? "Stop" : "Start mirroring",
                      systemImage: running ? "stop.fill" : "play.fill")
                    .frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
            .controlSize(.large)
            .tint(running ? .red : .green)
            .disabled(running ? controller.isStopping : blocker != nil)

            if let blocker {
                Text(blocker)
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }

            Text(controller.statusText)
                .font(.callout)
                .foregroundStyle(controller.phase.isError ? Color.red : Color.secondary)
                .lineLimit(1)
                .truncationMode(.tail)
                .help(statusHelp)
        }
    }

    private var statusHelp: String {
        if case .error(let code, let detail) = controller.phase {
            return detail.isEmpty ? code : "\(detail) [\(code)]"
        }
        return controller.statusText
    }

    // MARK: Footer

    private var footer: some View {
        HStack {
            Menu("More") {
                Button("Show test pattern") { controller.start(.testPattern) }
                    .disabled(controller.isSessionRunning || controller.startBlocker(for: .testPattern) != nil)
                Button("Show log") { LogWindowController.shared.show(log: controller.log) }
                Toggle("Verbose log", isOn: $controller.verboseLogging)
                    .disabled(controller.isBusy)
                Divider()
                Button("Quit TVCast") { NSApp.terminate(nil) }
                    .keyboardShortcut("q")
            }
            .menuStyle(.borderlessButton)
            .fixedSize()
            Spacer()
            if controller.isSessionRunning, controller.sessionKind == .testPattern {
                Text("Test pattern running")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
        }
    }
}

// MARK: - Building blocks

private struct SectionBlock<Content: View>: View {
    let title: String
    @ViewBuilder let content: Content

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            Text(title)
                .font(.subheadline.weight(.semibold))
                .foregroundStyle(.secondary)
            content
        }
    }
}

private struct Banner<Actions: View>: View {
    let systemImage: String
    let tint: Color
    let title: String
    var message: String?
    @ViewBuilder let actions: Actions

    init(systemImage: String, tint: Color, title: String, message: String? = nil,
         @ViewBuilder actions: () -> Actions) {
        self.systemImage = systemImage
        self.tint = tint
        self.title = title
        self.message = message
        self.actions = actions()
    }

    var body: some View {
        HStack(alignment: .top, spacing: 8) {
            Image(systemName: systemImage)
                .foregroundStyle(tint)
            VStack(alignment: .leading, spacing: 6) {
                Text(title)
                    .font(.callout.weight(.medium))
                    .fixedSize(horizontal: false, vertical: true)
                if let message {
                    Text(message)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
                actions
            }
            Spacer(minLength: 0)
        }
        .padding(10)
        .background(RoundedRectangle(cornerRadius: 8).fill(Color.secondary.opacity(0.12)))
    }
}
