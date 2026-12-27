import SwiftUI

/// Full V3.0 Music Mode Lyrics renderer for iPadOS supporting all 11 backgrounds,
/// 6 animations, 7 canvas effects, 6 bundled fonts, Ken Burns zoom, beat glow pulse,
/// tap-to-seek, and optional album header & timestamps.
struct LyricsView: View {
    let video: VideoItem
    let lyrics: LyricsData?
    @EnvironmentObject private var player: PlayerController
    @EnvironmentObject private var prefs: LyricsPrefs
    @EnvironmentObject private var appState: AppState

    @State private var kbZoom = false
    @State private var pulse = false
    @State private var showStudio = false

    private var bgOpt: LyricsBgOption { prefs.currentBg }
    private var fontOpt: LyricsFontOption { prefs.currentFont }
    private var accent: Color { bgOpt.accent }

    var body: some View {
        GeometryReader { geo in
            let isWide = geo.size.width > geo.size.height * 1.15
            ZStack {
                backgroundLayer
                    .frame(width: geo.size.width, height: geo.size.height)
                    .clipped()

                // Beat-reactive radial glow vignette
                if prefs.beatPulse && bgOpt.id != "amoled" {
                    RadialGradient(
                        colors: [.clear, .clear, accent.opacity(pulse && !appState.liteMotion ? 0.36 : 0.16)],
                        center: .center,
                        startRadius: geo.size.width * 0.15,
                        endRadius: geo.size.width * 0.85
                    )
                    .allowsHitTesting(false)
                }

                // Readability scrim
                if bgOpt.id != "amoled" && prefs.dimPercent > 0 {
                    let dim = prefs.dimPercent / 100.0
                    LinearGradient(
                        colors: [
                            Color.black.opacity(min(0.9, dim + 0.15)),
                            Color.black.opacity(dim),
                            Color.black.opacity(min(0.92, dim + 0.22)),
                        ],
                        startPoint: .top,
                        endPoint: .bottom
                    )
                    .allowsHitTesting(false)
                }

                // Live Canvas Effects
                LyricsEffectsView(
                    effectId: prefs.effectId,
                    accent: accent,
                    playing: player.isPlaying,
                    liteMotion: appState.liteMotion
                )

                // Content
                VStack(spacing: 12) {
                    if prefs.showHeader {
                        HStack(spacing: 12) {
                            AsyncImage(url: video.thumbnailURL.flatMap(URL.init)) { img in
                                img.resizable().aspectRatio(contentMode: .fill)
                            } placeholder: {
                                Color.white.opacity(0.12)
                            }
                            .frame(width: 48, height: 48)
                            .clipShape(RoundedRectangle(cornerRadius: 12))
                            .overlay(RoundedRectangle(cornerRadius: 12).stroke(Color.white.opacity(0.22), lineWidth: 1))

                            VStack(alignment: .leading, spacing: 2) {
                                Text(video.title)
                                    .font(.headline)
                                    .foregroundColor(.white)
                                    .lineLimit(1)
                                Text(video.channelName)
                                    .font(.caption)
                                    .foregroundColor(.white.opacity(0.75))
                                    .lineLimit(1)
                            }
                            Spacer()
                            Button {
                                showStudio = true
                            } label: {
                                Label("Lyrics Studio", systemImage: "sparkles")
                                    .font(.caption.weight(.semibold))
                                    .padding(.horizontal, 12)
                                    .padding(.vertical, 6)
                                    .background(Color.black.opacity(0.42))
                                    .overlay(Capsule().stroke(accent.opacity(0.6), lineWidth: 1))
                                    .clipShape(Capsule())
                                    .foregroundColor(.white)
                            }
                        }
                        .padding(.horizontal, isWide ? 28 : 20)
                        .padding(.top, 16)
                    } else {
                        HStack {
                            Spacer()
                            Button { showStudio = true } label: {
                                Image(systemName: "sparkles")
                                    .padding(10)
                                    .background(Color.black.opacity(0.38))
                                    .clipShape(Circle())
                                    .foregroundColor(accent)
                            }
                        }
                        .padding(.horizontal, 20)
                        .padding(.top, 12)
                    }

                    if let lyrics, !lyrics.lines.isEmpty {
                        lyricsScroll(lyrics: lyrics)
                    } else {
                        VStack(spacing: 10) {
                            Spacer()
                            Image(systemName: "music.note")
                                .font(.system(size: 38))
                                .foregroundColor(accent.opacity(0.85))
                            Text("Searching synced lyrics…")
                                .font(.headline)
                                .foregroundColor(.white.opacity(0.85))
                            Text("If unavailable, enjoy the ambient visual mode.")
                                .font(.caption)
                                .foregroundColor(.white.opacity(0.6))
                            Spacer()
                        }
                    }
                }
            }
            .cornerRadius(20)
            .onAppear {
                withAnimation(.easeInOut(duration: 20).repeatForever(autoreverses: true)) { kbZoom = true }
                withAnimation(.easeInOut(duration: 1.8).repeatForever(autoreverses: true)) { pulse = true }
            }
            .sheet(isPresented: $showStudio) {
                LyricsStudioView()
                    .environmentObject(prefs)
                    .environmentObject(appState)
                    .environmentObject(player)
            }
        }
    }

    @ViewBuilder
    private var backgroundLayer: some View {
        let kbScale: CGFloat = (prefs.kenBurns && player.isPlaying && !appState.liteMotion && bgOpt.id != "amoled" && bgOpt.id != "cover")
            ? (kbZoom ? 1.13 : 1.02) : 1.0
        let blurAmt: CGFloat = (!appState.liteMotion && bgOpt.id != "amoled" && bgOpt.id != "cover") ? prefs.blurRadius : 0

        switch bgOpt.id {
        case "amoled":
            Color.black
        case "cover":
            LinearGradient(
                colors: [Color(hex: 0x1E1438), Color(hex: 0x5B35A0), Color(hex: 0x110B20)],
                startPoint: .topLeading,
                endPoint: .bottomTrailing
            )
        case "custom":
            if let ui = prefs.loadCustomImage() {
                Image(uiImage: ui)
                    .resizable()
                    .aspectRatio(contentMode: .fill)
                    .scaleEffect(kbScale)
                    .blur(radius: blurAmt)
            } else if let fallback = prefs.bundledImage(named: "lyrics_bg_torii") {
                Image(uiImage: fallback)
                    .resizable()
                    .aspectRatio(contentMode: .fill)
                    .scaleEffect(kbScale)
                    .blur(radius: blurAmt)
            } else {
                Color.black
            }
        default:
            if let name = bgOpt.resourceName, let ui = prefs.bundledImage(named: name) {
                Image(uiImage: ui)
                    .resizable()
                    .aspectRatio(contentMode: .fill)
                    .scaleEffect(kbScale)
                    .blur(radius: blurAmt)
            } else {
                Color(hex: 0x14141F)
            }
        }
    }

    private func lyricsScroll(lyrics: LyricsData) -> some View {
        let posMs = Int64(player.currentTime * 1000)
        let activeIdx = max(0, lyrics.indexAt(posMs: posMs + 140))

        return ScrollViewReader { proxy in
            ScrollView(showsIndicators: false) {
                LazyVStack(alignment: prefs.alignCenter ? .center : .leading, spacing: 18) {
                    Spacer().frame(height: 60)
                    ForEach(Array(lyrics.lines.enumerated()), id: \.element.id) { idx, line in
                        let dist = idx - activeIdx
                        let isActive = dist == 0
                        lyricRow(line: line, dist: dist, isActive: isActive, posMs: posMs, synced: lyrics.synced)
                            .id(line.id)
                            .onTapGesture {
                                player.seek(to: Double(line.timeMs) / 1000.0)
                            }
                    }
                    Spacer().frame(height: 120)
                }
                .padding(.horizontal, 28)
            }
            .onChange(of: activeIdx) { newIdx in
                guard newIdx < lyrics.lines.count else { return }
                withAnimation(.spring(response: 0.52, dampingFraction: 0.85)) {
                    proxy.scrollTo(lyrics.lines[newIdx].id, anchor: .center)
                }
            }
        }
        .mask(
            LinearGradient(
                stops: [
                    .init(color: .clear, location: 0.0),
                    .init(color: .black, location: 0.14),
                    .init(color: .black, location: 0.82),
                    .init(color: .clear, location: 1.0),
                ],
                startPoint: .top,
                endPoint: .bottom
            )
        )
    }

    @ViewBuilder
    private func lyricRow(line: LyricLine, dist: Int, isActive: Bool, posMs: Int64, synced: Bool) -> some View {
        let d = abs(dist)
        let span = max(300.0, Double(line.endMs - line.timeMs))
        let prog = synced ? max(0.0, min(1.0, Double(posMs - line.timeMs) / span)) : 1.0
        let rawText = fontOpt.forceUppercase ? line.text.uppercased() : line.text
        let tsText = prefs.showTimestamps && synced ? "\(formatTime(line.timeMs))  " : ""
        let align: TextAlignment = prefs.alignCenter ? .center : .leading

        let opacity: Double = isActive ? 1.0 : (prefs.animId == "deck" ? max(0.14, 0.48 - Double(d) * 0.13) : max(0.16, 0.58 - Double(d) * 0.14))
        let scale: CGFloat = isActive ? (prefs.animId == "deck" ? 1.06 : 1.02) : (prefs.animId == "deck" ? 0.89 : 0.92)
        let blurAmt: CGFloat = (isActive || appState.liteMotion) ? 0 : (prefs.animId == "cinema" ? CGFloat(min(d, 4)) * 1.4 : CGFloat(min(d, 3)) * 0.7)
        let rotDeg: Double = (!isActive && prefs.animId == "deck") ? (dist < 0 ? 22 : -18) : 0

        HStack(spacing: 10) {
            if isActive && prefs.animId == "pill" {
                RoundedRectangle(cornerRadius: 4)
                    .fill(accent)
                    .frame(width: 4, height: CGFloat(prefs.fontSize) * 1.3)
            }
            if isActive && synced {
                activeTextView(rawText: rawText, tsText: tsText, progress: prog, align: align, posMs: posMs)
            } else {
                Text(tsText + rawText)
                    .font(fontOpt.font(size: prefs.fontSize))
                    .multilineTextAlignment(align)
                    .foregroundColor(.white)
                    .shadow(color: .black.opacity(0.65), radius: 8, x: 0, y: 2)
            }
        }
        .frame(maxWidth: .infinity, alignment: prefs.alignCenter ? .center : .leading)
        .padding(.horizontal, isActive && prefs.animId == "pill" ? 16 : 4)
        .padding(.vertical, isActive && prefs.animId == "pill" ? 10 : 2)
        .background(
            Group {
                if isActive && prefs.animId == "pill" {
                    RoundedRectangle(cornerRadius: 18)
                        .fill(Color.black.opacity(0.46))
                        .overlay(RoundedRectangle(cornerRadius: 18).stroke(Color.white.opacity(0.24), lineWidth: 1))
                }
            }
        )
        .opacity(opacity)
        .scaleEffect(scale)
        .blur(radius: blurAmt)
        .rotation3DEffect(.degrees(rotDeg), axis: (x: 1, y: 0, z: 0), perspective: 0.45)
        .animation(.spring(response: 0.46, dampingFraction: 0.82), value: isActive)
    }

    @ViewBuilder
    private func activeTextView(rawText: String, tsText: String, progress: Double, align: TextAlignment, posMs: Int64) -> some View {
        let baseFont = fontOpt.font(size: prefs.fontSize)
        switch prefs.animId {
        case "neon":
            let lead = max(0.01, min(0.98, progress * 1.05))
            let trail = min(1.0, lead + 0.08)
            Text(tsText + rawText)
                .font(baseFont)
                .multilineTextAlignment(align)
                .foregroundStyle(
                    LinearGradient(
                        stops: [
                            .init(color: .white, location: 0),
                            .init(color: accent, location: lead),
                            .init(color: .white.opacity(0.35), location: trail),
                            .init(color: .white.opacity(0.35), location: 1),
                        ],
                        startPoint: .leading,
                        endPoint: .trailing
                    )
                )
                .shadow(color: accent.opacity(0.75), radius: 14)

        case "typewriter":
            let shownCount = max(1, min(rawText.count, Int(ceil(progress * Double(rawText.count)))))
            let shown = String(rawText.prefix(shownCount))
            let rest = String(rawText.dropFirst(shownCount))
            let caret = ((posMs / 360) % 2 == 0) ? "|" : " "
            (Text(tsText).foregroundColor(.white.opacity(0.6))
             + Text(shown).foregroundColor(.white)
             + Text(caret).foregroundColor(accent)
             + Text(rest).foregroundColor(.white.opacity(0.18)))
                .font(baseFont)
                .multilineTextAlignment(align)
                .shadow(color: accent.opacity(0.72), radius: 14)

        case "wave":
            let lift = appState.liteMotion ? 0.0 : -sin(progress * .pi) * 6.0
            Text(tsText + rawText)
                .font(baseFont)
                .multilineTextAlignment(align)
                .foregroundColor(progress > 0.65 ? .white : accent)
                .offset(y: lift)
                .shadow(color: accent.opacity(0.78), radius: 16)

        case "cinema":
            Text(tsText + rawText)
                .font(baseFont)
                .multilineTextAlignment(align)
                .foregroundColor(.white.opacity(0.45 + 0.55 * progress))
                .offset(y: (1.0 - progress) * 8.0)
                .blur(radius: appState.liteMotion ? 0 : (1.0 - min(1.0, progress * 1.4)) * 3.5)
                .shadow(color: accent.opacity(0.68 * progress), radius: 14)

        default:
            Text(tsText + rawText)
                .font(baseFont)
                .multilineTextAlignment(align)
                .foregroundColor(.white)
                .shadow(color: accent.opacity(0.7), radius: 14)
        }
    }

    private func formatTime(_ ms: Int64) -> String {
        let sec = max(0, Int(ms / 1000))
        return String(format: "%d:%02d", sec / 60, sec % 60)
    }
}
