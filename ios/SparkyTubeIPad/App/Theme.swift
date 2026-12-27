import SwiftUI

enum SparkyThemeStyle: String, CaseIterable, Identifiable {
    case obsidian = "OBSIDIAN"
    case glass = "GLASS"
    case minimal = "MINIMAL"
    case pastel = "PASTEL"

    var id: String { rawValue }

    var label: String {
        switch self {
        case .obsidian: return "Obsidian M3"
        case .glass: return "Glass Pro"
        case .minimal: return "Minimal YT"
        case .pastel: return "Pastel Anime"
        }
    }

    var accent: Color {
        switch self {
        case .obsidian: return Color(hex: 0xFF453A)
        case .glass: return Color(hex: 0x7C5CFF)
        case .minimal: return Color(hex: 0xFF0033)
        case .pastel: return Color(hex: 0xF472B6)
        }
    }

    func background(amoled: Bool) -> Color {
        if amoled { return .black }
        switch self {
        case .obsidian: return Color(hex: 0x0C0D12)
        case .glass: return Color(hex: 0x0B0E18)
        case .minimal: return Color(hex: 0x0F0F0F)
        case .pastel: return Color(hex: 0x16101E)
        }
    }

    func surface(amoled: Bool) -> Color {
        if amoled { return Color(hex: 0x0D0D10) }
        switch self {
        case .obsidian: return Color(hex: 0x171821)
        case .glass: return Color(hex: 0x161A2B).opacity(0.76)
        case .minimal: return Color(hex: 0x1B1B1B)
        case .pastel: return Color(hex: 0x221830)
        }
    }

    var cardBorder: Color {
        switch self {
        case .obsidian: return Color.white.opacity(0.08)
        case .glass: return Color.white.opacity(0.18)
        case .minimal: return Color.white.opacity(0.06)
        case .pastel: return Color(hex: 0xF9A8D4).opacity(0.28)
        }
    }

    var cardCornerRadius: CGFloat {
        switch self {
        case .obsidian: return 16
        case .glass: return 20
        case .minimal: return 12
        case .pastel: return 22
        }
    }
}

enum SparkyCardLayout: String, CaseIterable, Identifiable {
    case rounded = "ROUNDED_CARD"
    case compact = "COMPACT_LIST"
    case edge = "EDGE_TO_EDGE"

    var id: String { rawValue }
    var label: String {
        switch self {
        case .rounded: return "Rounded Cards"
        case .compact: return "Compact List"
        case .edge: return "Edge-to-Edge"
        }
    }
}

extension Color {
    init(hex: UInt32, alpha: Double = 1.0) {
        let r = Double((hex >> 16) & 0xFF) / 255.0
        let g = Double((hex >> 8) & 0xFF) / 255.0
        let b = Double(hex & 0xFF) / 255.0
        self.init(.sRGB, red: r, green: g, blue: b, opacity: alpha)
    }
}
