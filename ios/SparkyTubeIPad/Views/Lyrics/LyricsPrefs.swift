import SwiftUI
import UIKit

struct LyricsBgOption: Identifiable, Hashable {
    let id: String
    let label: String
    let pack: String // "anime" | "voxel" | "special"
    let resourceName: String?
    let accentHex: UInt32
    let defaultEffect: String
    let defaultFont: String
    let defaultBlur: Double
    let defaultDim: Double

    var accent: Color { Color(hex: accentHex) }
}

struct LyricsAnimOption: Identifiable, Hashable {
    let id: String
    let label: String
    let desc: String
}

struct LyricsEffectOption: Identifiable, Hashable {
    let id: String
    let label: String
    let desc: String
}

struct LyricsFontOption: Identifiable, Hashable {
    let id: String
    let label: String
    let postScriptName: String
    let sizeScale: CGFloat
    let forceUppercase: Bool

    func font(size: CGFloat) -> Font {
        Font.custom(postScriptName, size: size * sizeScale)
    }
}

struct LyricsPreset: Identifiable, Hashable {
    var id: String { label }
    let label: String
    let bgId: String
    let animId: String
    let effectId: String
    let fontId: String
    let blur: Double
    let dim: Double
    let alignCenter: Bool
}

final class LyricsPrefs: ObservableObject {
    static let shared = LyricsPrefs()

    static let bgOptions: [LyricsBgOption] = [
        LyricsBgOption(id: "torii", label: "Torii Sunset", pack: "anime", resourceName: "lyrics_bg_torii", accentHex: 0xF9A8D4, defaultEffect: "sakura", defaultFont: "cinema", defaultBlur: 1, defaultDim: 32),
        LyricsBgOption(id: "river", label: "River Breeze", pack: "anime", resourceName: "lyrics_bg_river", accentHex: 0x6EE7B7, defaultEffect: "sunbeams", defaultFont: "poetic", defaultBlur: 2, defaultDim: 42),
        LyricsBgOption(id: "twilight", label: "Twilight Horizon", pack: "anime", resourceName: "lyrics_bg_twilight", accentHex: 0xFDBA74, defaultEffect: "stars", defaultFont: "cinema", defaultBlur: 1, defaultDim: 36),
        LyricsBgOption(id: "clouds", label: "Summer Clouds", pack: "anime", resourceName: "lyrics_bg_clouds", accentHex: 0x7DD3FC, defaultEffect: "bokeh", defaultFont: "rounded", defaultBlur: 2, defaultDim: 46),
        LyricsBgOption(id: "blossom", label: "Blossom Valley", pack: "voxel", resourceName: "lyrics_bg_blossom", accentHex: 0xFBCFE8, defaultEffect: "sakura", defaultFont: "pixel", defaultBlur: 2, defaultDim: 38),
        LyricsBgOption(id: "village", label: "Village Dusk", pack: "voxel", resourceName: "lyrics_bg_village", accentHex: 0xFCD34D, defaultEffect: "fireflies", defaultFont: "pixel", defaultBlur: 1, defaultDim: 40),
        LyricsBgOption(id: "lantern", label: "Lantern Path", pack: "voxel", resourceName: "lyrics_bg_lantern", accentHex: 0xFDE047, defaultEffect: "fireflies", defaultFont: "modern", defaultBlur: 2, defaultDim: 42),
        LyricsBgOption(id: "lotus", label: "Lotus Pond", pack: "voxel", resourceName: "lyrics_bg_lotus", accentHex: 0xF9A8D4, defaultEffect: "sunbeams", defaultFont: "poetic", defaultBlur: 2, defaultDim: 38),
        LyricsBgOption(id: "cover", label: "Cover Aura", pack: "special", resourceName: nil, accentHex: 0xC4B5FD, defaultEffect: "bokeh", defaultFont: "modern", defaultBlur: 0, defaultDim: 26),
        LyricsBgOption(id: "amoled", label: "AMOLED Pure", pack: "special", resourceName: nil, accentHex: 0xFF453A, defaultEffect: "none", defaultFont: "modern", defaultBlur: 0, defaultDim: 0),
        LyricsBgOption(id: "custom", label: "Custom Photo", pack: "special", resourceName: nil, accentHex: 0xE9D5FF, defaultEffect: "bokeh", defaultFont: "cinema", defaultBlur: 2, defaultDim: 36),
    ]

    static let animOptions: [LyricsAnimOption] = [
        LyricsAnimOption(id: "cinema", label: "Cinema Blur Reveal", desc: "Words glide up & unblur smoothly like an anime ED"),
        LyricsAnimOption(id: "wave", label: "Lyric Wave", desc: "Words lift with a glowing ripple wave"),
        LyricsAnimOption(id: "neon", label: "Liquid Karaoke Fill", desc: "Smooth L→R gradient sweep across letters"),
        LyricsAnimOption(id: "pill", label: "Glass Focus Card", desc: "Frosted glass card with glowing accent bar"),
        LyricsAnimOption(id: "typewriter", label: "Typewriter Beam", desc: "Letter-by-letter reveal with glowing caret"),
        LyricsAnimOption(id: "deck", label: "3D Float Deck", desc: "Active line tilts forward in 3D perspective"),
    ]

    static let effectOptions: [LyricsEffectOption] = [
        LyricsEffectOption(id: "sakura", label: "Sakura Petals", desc: "Drifting petals"),
        LyricsEffectOption(id: "fireflies", label: "Fireflies", desc: "Warm golden spores"),
        LyricsEffectOption(id: "rain", label: "Soft Rain", desc: "Moody streaks"),
        LyricsEffectOption(id: "stars", label: "Shooting Stars", desc: "Twinkles + meteor"),
        LyricsEffectOption(id: "sunbeams", label: "Sunbeams", desc: "Golden light rays"),
        LyricsEffectOption(id: "bokeh", label: "Bokeh Orbs", desc: "Soft light float"),
        LyricsEffectOption(id: "none", label: "Clean", desc: "No particles"),
    ]

    static let fontOptions: [LyricsFontOption] = [
        LyricsFontOption(id: "modern", label: "Modern Sans", postScriptName: "Poppins-Regular", sizeScale: 0.96, forceUppercase: false),
        LyricsFontOption(id: "cinema", label: "Cinema Serif", postScriptName: "DMSerifDisplay-Regular", sizeScale: 1.06, forceUppercase: false),
        LyricsFontOption(id: "poetic", label: "Poetic Italic", postScriptName: "InstrumentSerif-Italic", sizeScale: 1.22, forceUppercase: false),
        LyricsFontOption(id: "pixel", label: "Voxel Pixel", postScriptName: "Silkscreen-Bold", sizeScale: 0.78, forceUppercase: true),
        LyricsFontOption(id: "poster", label: "Poster Caps", postScriptName: "BebasNeue-Regular", sizeScale: 1.18, forceUppercase: true),
        LyricsFontOption(id: "rounded", label: "Soft Rounded", postScriptName: "VarelaRound-Regular", sizeScale: 0.96, forceUppercase: false),
    ]

    static let presets: [LyricsPreset] = [
        LyricsPreset(label: "Torii Dream", bgId: "torii", animId: "cinema", effectId: "sakura", fontId: "cinema", blur: 1, dim: 32, alignCenter: true),
        LyricsPreset(label: "Voxel Fireflies", bgId: "village", animId: "typewriter", effectId: "fireflies", fontId: "pixel", blur: 1, dim: 40, alignCenter: false),
        LyricsPreset(label: "Rainy Twilight", bgId: "twilight", animId: "neon", effectId: "rain", fontId: "poetic", blur: 2, dim: 38, alignCenter: false),
        LyricsPreset(label: "Lotus Sunbeams", bgId: "lotus", animId: "wave", effectId: "sunbeams", fontId: "rounded", blur: 2, dim: 38, alignCenter: true),
        LyricsPreset(label: "Lantern Glass", bgId: "lantern", animId: "pill", effectId: "fireflies", fontId: "modern", blur: 3, dim: 42, alignCenter: false),
    ]

    @AppStorage("lv3_bg") var bgId: String = "torii"
    @AppStorage("lv3_anim") var animId: String = "cinema"
    @AppStorage("lv3_fx") var effectId: String = "sakura"
    @AppStorage("lv3_font") var fontId: String = "cinema"
    @AppStorage("lv3_blur") var blurRadius: Double = 1
    @AppStorage("lv3_dim") var dimPercent: Double = 32
    @AppStorage("lv3_size") var fontSize: Double = 28
    @AppStorage("lv3_center") var alignCenter: Bool = true
    @AppStorage("lv3_kb") var kenBurns: Bool = true
    @AppStorage("lv3_pulse") var beatPulse: Bool = true
    @AppStorage("lv3_header") var showHeader: Bool = true
    @AppStorage("lv3_ts") var showTimestamps: Bool = false
    @Published var customBgVersion: Int = 0

    var currentBg: LyricsBgOption { Self.bgOptions.first { $0.id == bgId } ?? Self.bgOptions[0] }
    var currentAnim: LyricsAnimOption { Self.animOptions.first { $0.id == animId } ?? Self.animOptions[0] }
    var currentEffect: LyricsEffectOption { Self.effectOptions.first { $0.id == effectId } ?? Self.effectOptions[0] }
    var currentFont: LyricsFontOption { Self.fontOptions.first { $0.id == fontId } ?? Self.fontOptions[0] }

    func selectBg(_ opt: LyricsBgOption, applyDefaults: Bool = true) {
        bgId = opt.id
        if applyDefaults && opt.pack != "special" {
            effectId = opt.defaultEffect
            fontId = opt.defaultFont
            blurRadius = opt.defaultBlur
            dimPercent = opt.defaultDim
        }
        objectWillChange.send()
    }

    func applyPreset(_ preset: LyricsPreset) {
        bgId = preset.bgId
        animId = preset.animId
        effectId = preset.effectId
        fontId = preset.fontId
        blurRadius = preset.blur
        dimPercent = preset.dim
        alignCenter = preset.alignCenter
        objectWillChange.send()
    }

    var customBgURL: URL {
        let docs = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first!
        return docs.appendingPathComponent("lyrics_custom_bg.jpg")
    }

    func loadCustomImage() -> UIImage? {
        UIImage(contentsOfFile: customBgURL.path)
    }

    func saveCustomImageData(_ data: Data) -> Bool {
        guard let img = UIImage(data: data) else { return false }
        let maxEdge: CGFloat = 1440
        let scale = min(1.0, maxEdge / max(img.size.width, img.size.height))
        let target = CGSize(width: max(1, img.size.width * scale), height: max(1, img.size.height * scale))
        let renderer = UIGraphicsImageRenderer(size: target)
        let resized = renderer.image { _ in img.draw(in: CGRect(origin: .zero, size: target)) }
        guard let jpeg = resized.jpegData(compressionQuality: 0.85) else { return false }
        do {
            try jpeg.write(to: customBgURL, options: .atomic)
            bgId = "custom"
            customBgVersion += 1
            return true
        } catch {
            return false
        }
    }

    func bundledImage(named name: String) -> UIImage? {
        if let url = Bundle.main.url(forResource: name, withExtension: "jpg") {
            return UIImage(contentsOfFile: url.path)
        }
        return UIImage(named: name)
    }
}
