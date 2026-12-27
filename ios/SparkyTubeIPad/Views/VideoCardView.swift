import SwiftUI

struct VideoCardView: View {
    let video: VideoItem
    let layout: SparkyCardLayout
    let theme: SparkyThemeStyle
    let amoled: Bool
    let onPlay: () -> Void
    let onDownload: () -> Void
    let onSave: () -> Void
    let onNotInterested: () -> Void
    let onHideChannel: () -> Void

    var body: some View {
        Group {
            switch layout {
            case .compact:
                compactLayout
            case .edge:
                cardContent(corner: 0, pad: 0, showBorder: false)
            case .rounded:
                cardContent(corner: theme.cardCornerRadius, pad: 8, showBorder: true)
            }
        }
        .contentShape(Rectangle())
        .onTapGesture(perform: onPlay)
        .contextMenu {
            Button(action: onPlay) { Label("Play", systemImage: "play.fill") }
            Button(action: onSave) { Label("Save to Library", systemImage: "bookmark") }
            Button(action: onDownload) { Label("Download MP4", systemImage: "arrow.down.circle") }
            Divider()
            Button(action: onNotInterested) { Label("Not Interested", systemImage: "hand.thumbsdown") }
            if !video.channelName.isEmpty {
                Button(role: .destructive, action: onHideChannel) {
                    Label("Hide \(video.channelName)", systemImage: "eye.slash")
                }
            }
        }
    }

    private func cardContent(corner: CGFloat, pad: CGFloat, showBorder: Bool) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            ZStack(alignment: .bottomTrailing) {
                AsyncImage(url: video.thumbnailURL.flatMap(URL.init)) { img in
                    img.resizable().aspectRatio(16 / 9, contentMode: .fill)
                } placeholder: {
                    Rectangle().fill(Color.white.opacity(0.08)).aspectRatio(16 / 9, contentMode: .fit)
                }
                .clipped()
                .clipShape(RoundedRectangle(cornerRadius: max(0, corner - 4)))

                // Badges
                HStack(spacing: 4) {
                    if video.isMembersOnly {
                        badge("MEMBERS", bg: Color(hex: 0x059669))
                    }
                    if video.isAgeRestricted {
                        badge("18+", bg: Color(hex: 0xDC2626))
                    }
                    if video.isLive {
                        badge("LIVE", bg: Color(hex: 0xEF4444))
                    } else if let dur = video.durationText, !dur.isEmpty {
                        badge(dur, bg: .black.opacity(0.82))
                    }
                }
                .padding(6)
            }

            HStack(alignment: .top, spacing: 10) {
                AsyncImage(url: video.channelAvatarURL.flatMap(URL.init)) { img in
                    img.resizable().aspectRatio(contentMode: .fill)
                } placeholder: {
                    Circle().fill(theme.accent.opacity(0.28))
                        .overlay(Text(String(video.channelName.prefix(1)).uppercased()).font(.caption.bold()).foregroundColor(.white))
                }
                .frame(width: 34, height: 34)
                .clipShape(Circle())

                VStack(alignment: .leading, spacing: 3) {
                    Text(video.title)
                        .font(.subheadline.weight(.semibold))
                        .foregroundColor(.white)
                        .lineLimit(2)
                    Text(metaLine)
                        .font(.caption)
                        .foregroundColor(.white.opacity(0.64))
                        .lineLimit(2)
                }
                Spacer(minLength: 0)
            }
            .padding(.horizontal, layout == .edge ? 8 : 2)
            .padding(.bottom, layout == .edge ? 8 : 2)
        }
        .padding(pad)
        .background(showBorder ? theme.surface(amoled: amoled) : Color.clear)
        .clipShape(RoundedRectangle(cornerRadius: corner))
        .overlay(
            RoundedRectangle(cornerRadius: corner)
                .stroke(showBorder ? theme.cardBorder : Color.clear, lineWidth: 1)
        )
    }

    private var compactLayout: some View {
        HStack(spacing: 12) {
            ZStack(alignment: .bottomTrailing) {
                AsyncImage(url: video.thumbnailURL.flatMap(URL.init)) { img in
                    img.resizable().aspectRatio(16 / 9, contentMode: .fill)
                } placeholder: {
                    Color.white.opacity(0.08)
                }
                .frame(width: 152, height: 86)
                .clipped()
                .clipShape(RoundedRectangle(cornerRadius: 10))

                if video.isLive {
                    badge("LIVE", bg: Color(hex: 0xEF4444)).padding(4)
                } else if let dur = video.durationText, !dur.isEmpty {
                    badge(dur, bg: .black.opacity(0.82)).padding(4)
                }
            }

            VStack(alignment: .leading, spacing: 4) {
                Text(video.title)
                    .font(.subheadline.weight(.semibold))
                    .foregroundColor(.white)
                    .lineLimit(2)
                Text(video.channelName)
                    .font(.caption.weight(.medium))
                    .foregroundColor(.white.opacity(0.75))
                    .lineLimit(1)
                Text([video.viewCountText, video.publishedText].compactMap { $0 }.joined(separator: " • "))
                    .font(.caption2)
                    .foregroundColor(.white.opacity(0.55))
                    .lineLimit(1)
                if video.isMembersOnly || video.isAgeRestricted {
                    HStack(spacing: 4) {
                        if video.isMembersOnly { badge("MEMBERS", bg: Color(hex: 0x059669)) }
                        if video.isAgeRestricted { badge("18+", bg: Color(hex: 0xDC2626)) }
                    }
                }
            }
            Spacer(minLength: 0)
        }
        .padding(8)
        .background(theme.surface(amoled: amoled))
        .clipShape(RoundedRectangle(cornerRadius: 14))
        .overlay(RoundedRectangle(cornerRadius: 14).stroke(theme.cardBorder, lineWidth: 1))
    }

    private var metaLine: String {
        [video.channelName, video.viewCountText, video.publishedText]
            .compactMap { $0?.isEmpty == false ? $0 : nil }
            .joined(separator: " • ")
    }

    private func badge(_ text: String, bg: Color) -> some View {
        Text(text)
            .font(.system(size: 10, weight: .bold))
            .foregroundColor(.white)
            .padding(.horizontal, 5)
            .padding(.vertical, 2)
            .background(bg)
            .clipShape(RoundedRectangle(cornerRadius: 4))
    }
}
