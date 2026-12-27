import SwiftUI
import PhotosUI

/// Full iPadOS Lyrics Studio V3.0 customizer (live preview + Quick Vibes + all 8 BGs + gallery photo + 6 animations + 7 effects + 6 fonts + sliders).
struct LyricsStudioView: View {
    @EnvironmentObject private var prefs: LyricsPrefs
    @EnvironmentObject private var appState: AppState
    @EnvironmentObject private var player: PlayerController
    @Environment(\.dismiss) private var dismiss

    @State private var bgPack = "all"
    @State private var pickedItem: PhotosPickerItem?

    private let columns = [GridItem(.adaptive(minimum: 150), spacing: 10)]

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 20) {
                    previewCard

                    // Quick Vibes
                    VStack(alignment: .leading, spacing: 10) {
                        Text("Quick Vibes").font(.headline)
                        ScrollView(.horizontal, showsIndicators: false) {
                            HStack(spacing: 8) {
                                ForEach(LyricsPrefs.presets) { p in
                                    let active = prefs.bgId == p.bgId && prefs.animId == p.animId && prefs.effectId == p.effectId && prefs.fontId == p.fontId
                                    Button {
                                        prefs.applyPreset(p)
                                    } label: {
                                        Text(p.label)
                                            .font(.subheadline.weight(.semibold))
                                            .padding(.horizontal, 14)
                                            .padding(.vertical, 8)
                                            .background(active ? appState.theme.accent : Color.white.opacity(0.08))
                                            .foregroundColor(.white)
                                            .clipShape(Capsule())
                                    }
                                }
                            }
                        }
                    }

                    // 1. Backgrounds
                    VStack(alignment: .leading, spacing: 10) {
                        HStack {
                            Text("1. Scenic Backgrounds").font(.headline)
                            Spacer()
                            Picker("Pack", selection: $bgPack) {
                                Text("All").tag("all")
                                Text("Anime").tag("anime")
                                Text("Voxel").tag("voxel")
                                Text("Special").tag("special")
                            }
                            .pickerStyle(.segmented)
                            .frame(maxWidth: 280)
                        }

                        let list = LyricsPrefs.bgOptions.filter { bgPack == "all" || $0.pack == bgPack }
                        LazyVGrid(columns: columns, spacing: 10) {
                            ForEach(list) { opt in
                                bgTile(opt)
                            }
                        }

                        PhotosPicker(selection: $pickedItem, matching: .images) {
                            Label("Pick Custom Photo from Gallery", systemImage: "photo.on.rectangle.angled")
                                .font(.subheadline.weight(.semibold))
                                .frame(maxWidth: .infinity)
                                .padding(.vertical, 10)
                                .background(Color.white.opacity(0.08))
                                .clipShape(RoundedRectangle(cornerRadius: 12))
                        }
                    }

                    // 2. Animations
                    VStack(alignment: .leading, spacing: 10) {
                        Text("2. Lyric Animations").font(.headline)
                        LazyVGrid(columns: [GridItem(.adaptive(minimum: 220), spacing: 10)], spacing: 10) {
                            ForEach(LyricsPrefs.animOptions) { opt in
                                let sel = prefs.animId == opt.id
                                Button {
                                    prefs.animId = opt.id
                                } label: {
                                    HStack {
                                        VStack(alignment: .leading, spacing: 2) {
                                            Text(opt.label).font(.subheadline.weight(.semibold)).foregroundColor(.white)
                                            Text(opt.desc).font(.caption).foregroundColor(.white.opacity(0.65)).multilineTextAlignment(.leading)
                                        }
                                        Spacer()
                                        if sel { Image(systemName: "checkmark.circle.fill").foregroundColor(appState.theme.accent) }
                                    }
                                    .padding(12)
                                    .background(sel ? appState.theme.accent.opacity(0.18) : Color.white.opacity(0.06))
                                    .overlay(RoundedRectangle(cornerRadius: 14).stroke(sel ? appState.theme.accent : Color.white.opacity(0.1), lineWidth: sel ? 1.5 : 1))
                                    .clipShape(RoundedRectangle(cornerRadius: 14))
                                }
                            }
                        }
                    }

                    // 3. Effects
                    VStack(alignment: .leading, spacing: 10) {
                        Text("3. Live Canvas Effects").font(.headline)
                        LazyVGrid(columns: [GridItem(.adaptive(minimum: 150), spacing: 10)], spacing: 10) {
                            ForEach(LyricsPrefs.effectOptions) { opt in
                                let sel = prefs.effectId == opt.id
                                Button {
                                    prefs.effectId = opt.id
                                } label: {
                                    HStack {
                                        VStack(alignment: .leading, spacing: 2) {
                                            Text(opt.label).font(.subheadline.weight(.semibold)).foregroundColor(.white)
                                            Text(opt.desc).font(.caption2).foregroundColor(.white.opacity(0.65))
                                        }
                                        Spacer()
                                        if sel { Image(systemName: "checkmark.circle.fill").foregroundColor(appState.theme.accent) }
                                    }
                                    .padding(10)
                                    .background(sel ? appState.theme.accent.opacity(0.18) : Color.white.opacity(0.06))
                                    .overlay(RoundedRectangle(cornerRadius: 12).stroke(sel ? appState.theme.accent : Color.white.opacity(0.1), lineWidth: sel ? 1.5 : 1))
                                    .clipShape(RoundedRectangle(cornerRadius: 12))
                                }
                            }
                        }
                    }

                    // 4. Fonts
                    VStack(alignment: .leading, spacing: 10) {
                        Text("4. Typography & Fonts").font(.headline)
                        LazyVGrid(columns: [GridItem(.adaptive(minimum: 165), spacing: 10)], spacing: 10) {
                            ForEach(LyricsPrefs.fontOptions) { opt in
                                let sel = prefs.fontId == opt.id
                                Button {
                                    prefs.fontId = opt.id
                                } label: {
                                    HStack {
                                        VStack(alignment: .leading, spacing: 2) {
                                            Text(opt.forceUppercase ? "AA LYRICS" : "Aa Lyrics")
                                                .font(opt.font(size: 18))
                                                .foregroundColor(.white)
                                            Text(opt.label).font(.caption).foregroundColor(.white.opacity(0.65))
                                        }
                                        Spacer()
                                        if sel { Image(systemName: "checkmark.circle.fill").foregroundColor(appState.theme.accent) }
                                    }
                                    .padding(12)
                                    .background(sel ? appState.theme.accent.opacity(0.18) : Color.white.opacity(0.06))
                                    .overlay(RoundedRectangle(cornerRadius: 14).stroke(sel ? appState.theme.accent : Color.white.opacity(0.1), lineWidth: sel ? 1.5 : 1))
                                    .clipShape(RoundedRectangle(cornerRadius: 14))
                                }
                            }
                        }
                    }

                    // 5. Atmosphere & Layout
                    VStack(alignment: .leading, spacing: 12) {
                        Text("5. Atmosphere & Layout Tuning").font(.headline)
                        VStack(spacing: 14) {
                            sliderRow("BG Blur", value: $prefs.blurRadius, range: 0...16, unit: "pt")
                            sliderRow("BG Dim / Scrim", value: $prefs.dimPercent, range: 0...80, unit: "%")
                            sliderRow("Text Size", value: $prefs.fontSize, range: 18...38, unit: "pt")
                            Toggle("Center align lyrics", isOn: $prefs.alignCenter)
                            Toggle("Slow Ken Burns zoom", isOn: $prefs.kenBurns)
                            Toggle("Beat glow pulse", isOn: $prefs.beatPulse)
                            Toggle("Show track header", isOn: $prefs.showHeader)
                            Toggle("Show line timestamps", isOn: $prefs.showTimestamps)
                        }
                        .padding(16)
                        .background(Color.white.opacity(0.05))
                        .clipShape(RoundedRectangle(cornerRadius: 16))
                    }
                }
                .padding(20)
            }
            .background(appState.theme.background(amoled: appState.amoledEnabled).ignoresSafeArea())
            .navigationTitle("Lyrics Studio (V3.0)")
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("Done") { dismiss() }
                }
            }
            .onChange(of: pickedItem) { item in
                guard let item else { return }
                Task {
                    if let data = try? await item.loadTransferable(type: Data.self) {
                        await MainActor.run { _ = prefs.saveCustomImageData(data) }
                    }
                }
            }
        }
    }

    private var previewCard: some View {
        let bg = prefs.currentBg
        let font = prefs.currentFont
        return ZStack {
            Group {
                if bg.id == "amoled" {
                    Color.black
                } else if bg.id == "cover" {
                    LinearGradient(colors: [Color(hex: 0x281A45), Color(hex: 0x5D3BA8), Color(hex: 0x150E24)], startPoint: .topLeading, endPoint: .bottomTrailing)
                } else if bg.id == "custom", let ui = prefs.loadCustomImage() {
                    Image(uiImage: ui).resizable().aspectRatio(contentMode: .fill).blur(radius: prefs.blurRadius * 0.6)
                } else if let name = bg.resourceName, let ui = prefs.bundledImage(named: name) {
                    Image(uiImage: ui).resizable().aspectRatio(contentMode: .fill).blur(radius: prefs.blurRadius * 0.6)
                } else {
                    Color(hex: 0x11111A)
                }
            }
            if bg.id != "amoled" { Color.black.opacity(prefs.dimPercent / 100.0) }
            LyricsEffectsView(effectId: prefs.effectId, accent: bg.accent, playing: true, liteMotion: appState.liteMotion)

            VStack(alignment: prefs.alignCenter ? .center : .leading, spacing: 6) {
                Text(font.forceUppercase ? "SOFT BREEZE TONIGHT" : "Soft breeze tonight")
                    .font(font.font(size: 14))
                    .foregroundColor(.white.opacity(0.55))
                let line = font.forceUppercase ? "PETALS DRIFTING PAST THE GATE" : "Petals drifting past the gate"
                Text(prefs.animId == "typewriter" ? "\(line)|" : line)
                    .font(font.font(size: 22))
                    .foregroundColor(.white)
                    .shadow(color: bg.accent.opacity(0.8), radius: 14)
                    .multilineTextAlignment(prefs.alignCenter ? .center : .leading)
                Text("\(bg.label) · \(prefs.currentAnim.label) · \(prefs.currentEffect.label)")
                    .font(.caption)
                    .foregroundColor(bg.accent)
            }
            .padding(20)
        }
        .frame(height: 190)
        .clipShape(RoundedRectangle(cornerRadius: 22))
        .overlay(RoundedRectangle(cornerRadius: 22).stroke(bg.accent.opacity(0.45), lineWidth: 1))
    }

    private func bgTile(_ opt: LyricsBgOption) -> some View {
        let sel = prefs.bgId == opt.id
        return Button {
            prefs.selectBg(opt, applyDefaults: true)
        } label: {
            ZStack(alignment: .bottomLeading) {
                Group {
                    if opt.id == "amoled" {
                        Color.black
                    } else if opt.id == "cover" {
                        LinearGradient(colors: [Color(hex: 0x4F46E5), Color(hex: 0x9333EA), Color(hex: 0xEC4899)], startPoint: .topLeading, endPoint: .bottomTrailing)
                    } else if opt.id == "custom", let ui = prefs.loadCustomImage() {
                        Image(uiImage: ui).resizable().aspectRatio(contentMode: .fill)
                    } else if let name = opt.resourceName, let ui = prefs.bundledImage(named: name) {
                        Image(uiImage: ui).resizable().aspectRatio(contentMode: .fill)
                    } else {
                        Color.white.opacity(0.1).overlay(Image(systemName: "photo").foregroundColor(.white.opacity(0.6)))
                    }
                }
                .frame(height: 92)
                .clipped()

                LinearGradient(colors: [.clear, .black.opacity(0.82)], startPoint: .center, endPoint: .bottom)
                Text(opt.label)
                    .font(.caption.weight(.semibold))
                    .foregroundColor(.white)
                    .padding(8)
                    .lineLimit(1)

                if sel {
                    Image(systemName: "checkmark.circle.fill")
                        .foregroundColor(appState.theme.accent)
                        .padding(6)
                        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topTrailing)
                }
            }
            .clipShape(RoundedRectangle(cornerRadius: 14))
            .overlay(RoundedRectangle(cornerRadius: 14).stroke(sel ? appState.theme.accent : Color.white.opacity(0.12), lineWidth: sel ? 2 : 1))
        }
    }

    private func sliderRow(_ label: String, value: Binding<Double>, range: ClosedRange<Double>, unit: String) -> some View {
        VStack(spacing: 4) {
            HStack {
                Text(label).font(.subheadline)
                Spacer()
                Text("\(Int(value.wrappedValue))\(unit)").font(.caption.monospacedDigit()).foregroundColor(.white.opacity(0.7))
            }
            Slider(value: value, in: range)
                .tint(appState.theme.accent)
        }
    }
}
