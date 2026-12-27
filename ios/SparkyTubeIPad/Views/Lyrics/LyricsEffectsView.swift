import SwiftUI

private struct FxSeed {
    let x0: Double
    let y0: Double
    let r: Double
    let vx: Double
    let vy: Double
    let phase: Double
    let rotSpeed: Double
    let alpha: Double
    let len: Double
}

/// Real-time SwiftUI TimelineView + Canvas atmospheric effect layer for V3.0 Lyrics Mode.
struct LyricsEffectsView: View {
    let effectId: String
    let accent: Color
    let playing: Bool
    let liteMotion: Bool

    private var seeds: [FxSeed] {
        let base: Int
        switch effectId {
        case "sakura": base = 24
        case "fireflies": base = 26
        case "rain": base = 58
        case "stars": base = 52
        case "sunbeams": base = 5
        case "bokeh": base = 16
        default: base = 0
        }
        let count = liteMotion ? max(3, Int(Double(base) * 0.45)) : base
        return (0..<count).map { i in
            func h(_ k: Int) -> Double {
                let s = sin(Double((i + 1) * 127 + k * 311 + effectId.count * 17)) * 43758.5453
                return s - floor(s)
            }
            return FxSeed(
                x0: h(1),
                y0: h(2),
                r: effectId == "bokeh" ? 18 + h(3) * 34 : effectId == "sakura" ? 5 + h(3) * 5.5 : 2 + h(3) * 3,
                vx: effectId == "sakura" ? 0.018 + h(4) * 0.025 : effectId == "rain" ? -0.14 - h(4) * 0.08 : (h(4) - 0.5) * 0.02,
                vy: effectId == "sakura" ? 0.045 + h(5) * 0.05 : effectId == "rain" ? 0.9 + h(5) * 0.65 : effectId == "fireflies" ? -0.022 - h(5) * 0.03 : -0.015 - h(5) * 0.02,
                phase: h(6) * .pi * 2,
                rotSpeed: (h(7) - 0.5) * 1.8,
                alpha: 0.25 + h(8) * 0.62,
                len: 16 + h(9) * 24
            )
        }
    }

    var body: some View {
        if effectId == "none" {
            EmptyView()
        } else {
            TimelineView(.animation(minimumInterval: liteMotion ? 1.0 / 24.0 : 1.0 / 60.0, paused: !playing)) { timeline in
                let t = timeline.date.timeIntervalSinceReferenceDate
                Canvas { ctx, size in
                    let w = size.width
                    let h = size.height
                    guard w > 1, h > 1 else { return }
                    let list = seeds

                    switch effectId {
                    case "sakura":
                        for p in list {
                            let x = wrap01(p.x0 + p.vx * t + sin(t * 0.9 + p.phase) * 0.035) * w
                            let y = wrap01(p.y0 + p.vy * t) * h
                            var c = ctx
                            c.translateBy(x: x, y: y)
                            c.rotate(by: .radians(p.phase + t * p.rotSpeed))
                            let rect = CGRect(x: -p.r, y: -p.r * 0.55, width: p.r * 2, height: p.r * 1.1)
                            c.fill(Path(ellipseIn: rect), with: .color(Color(hex: 0xFFC1DA).opacity(p.alpha * 0.85)))
                            let inner = CGRect(x: -p.r * 0.5, y: -p.r * 0.3, width: p.r * 0.9, height: p.r * 0.45)
                            c.fill(Path(ellipseIn: inner), with: .color(Color(hex: 0xFFE8F2).opacity(p.alpha * 0.7)))
                        }
                    case "fireflies":
                        for p in list {
                            let x = wrap01(p.x0 + p.vx * t + sin(t * 0.65 + p.phase) * 0.025) * w
                            let y = wrap01(p.y0 + p.vy * t + cos(t * 0.45 + p.phase) * 0.015) * h
                            let pulse = 0.28 + 0.72 * (0.5 + 0.5 * sin(t * 2.1 + p.phase))
                            let rad = p.r * 5.2
                            let pt = CGPoint(x: x, y: y)
                            let g = Gradient(colors: [
                                Color(hex: 0xFFF5B0).opacity(p.alpha * pulse),
                                Color(hex: 0xFBBF24).opacity(p.alpha * pulse * 0.5),
                                .clear,
                            ])
                            ctx.fill(
                                Path(ellipseIn: CGRect(x: x - rad, y: y - rad, width: rad * 2, height: rad * 2)),
                                with: .radialGradient(g, center: pt, startRadius: 0, endRadius: rad)
                            )
                        }
                    case "rain":
                        for p in list {
                            let x = wrap01(p.x0 + p.vx * t) * w
                            let y = wrap01(p.y0 + p.vy * t) * h
                            var path = Path()
                            path.move(to: CGPoint(x: x, y: y))
                            path.addLine(to: CGPoint(x: x - p.len * 0.22, y: y + p.len))
                            ctx.stroke(path, with: .color(Color(hex: 0xD2E8FF).opacity(p.alpha * 0.48)), lineWidth: 1.1)
                        }
                    case "stars":
                        for p in list {
                            let tw = 0.2 + 0.8 * (0.5 + 0.5 * sin(t * 2.3 + p.phase))
                            let x = p.x0 * w
                            let y = p.y0 * h * 0.85
                            let d = p.r * 1.1
                            ctx.fill(
                                Path(ellipseIn: CGRect(x: x - d / 2, y: y - d / 2, width: d, height: d)),
                                with: .color(Color(hex: 0xFFFAF0).opacity(p.alpha * tw))
                            )
                        }
                        let cycle = t.truncatingRemainder(dividingBy: 4.5)
                        if cycle < 0.75 {
                            let u = cycle / 0.75
                            let a = sin(u * .pi) * 0.9
                            let sx = w * (0.1 + 0.72 * u)
                            let sy = h * (0.08 + 0.32 * u)
                            var path = Path()
                            path.move(to: CGPoint(x: sx, y: sy))
                            path.addLine(to: CGPoint(x: sx - 64, y: sy - 30))
                            ctx.stroke(
                                path,
                                with: .linearGradient(
                                    Gradient(colors: [.white.opacity(a), .clear]),
                                    startPoint: CGPoint(x: sx, y: sy),
                                    endPoint: CGPoint(x: sx - 64, y: sy - 30)
                                ),
                                lineWidth: 2.0
                            )
                        }
                    case "sunbeams":
                        for (i, p) in list.enumerated() {
                            let sway = sin(t * 0.4 + p.phase) * w * 0.08
                            let x0 = (w * Double(i) / Double(max(1, list.count))) + sway
                            let a = 0.08 + 0.06 * sin(t * 0.65 + p.phase)
                            var path = Path()
                            path.move(to: CGPoint(x: x0 - w * 0.05, y: 0))
                            path.addLine(to: CGPoint(x: x0 + w * 0.14, y: 0))
                            path.addLine(to: CGPoint(x: x0 + w * 0.48, y: h))
                            path.addLine(to: CGPoint(x: x0 + w * 0.22, y: h))
                            path.closeSubpath()
                            ctx.fill(
                                path,
                                with: .linearGradient(
                                    Gradient(colors: [
                                        Color(hex: 0xFFF4C8).opacity(a * 1.9),
                                        Color(hex: 0xFFE0A0).opacity(a * 0.8),
                                        .clear,
                                    ]),
                                    startPoint: CGPoint(x: x0, y: 0),
                                    endPoint: CGPoint(x: x0 + w * 0.25, y: h)
                                )
                            )
                        }
                    case "bokeh":
                        for p in list {
                            let x = wrap01(p.x0 + p.vx * t) * w
                            let y = wrap01(p.y0 + p.vy * t) * h
                            let pt = CGPoint(x: x, y: y)
                            let g = Gradient(colors: [
                                Color.white.opacity(p.alpha * 0.22),
                                accent.opacity(p.alpha * 0.16),
                                .clear,
                            ])
                            ctx.fill(
                                Path(ellipseIn: CGRect(x: x - p.r, y: y - p.r, width: p.r * 2, height: p.r * 2)),
                                with: .radialGradient(g, center: pt, startRadius: 0, endRadius: p.r)
                            )
                        }
                    default:
                        break
                    }
                }
            }
            .allowsHitTesting(false)
        }
    }

    private func wrap01(_ v: Double) -> Double {
        let m = v.truncatingRemainder(dividingBy: 1.0)
        return m < 0 ? m + 1.0 : m
    }
}
