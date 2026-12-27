import SwiftUI

struct AudioFxView: View {
    @EnvironmentObject private var appState: AppState
    private let freqLabels = ["31", "62", "125", "250", "500", "1K", "2K", "4K", "8K", "16K"]

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 18) {
                HStack {
                    VStack(alignment: .leading, spacing: 2) {
                        Text("LunoFX C++ Audio Engine").font(.title3.bold())
                        Text("Backed by portable SparkyCore DSP (EQ, bass shelf, reverb, 8D auto-pan, limiter).")
                            .font(.caption).foregroundColor(.secondary)
                    }
                    Spacer()
                    Toggle("Enabled", isOn: binding(\.enabled)).labelsHidden()
                }
                .padding(16)
                .background(appState.theme.surface(amoled: appState.amoledEnabled))
                .clipShape(RoundedRectangle(cornerRadius: 16))

                // Presets
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        ForEach(AudioFxState.presets, id: \.0) { name, preset in
                            Button(name) { appState.applyAudioFx(preset) }
                                .font(.subheadline.weight(.semibold))
                                .padding(.horizontal, 14)
                                .padding(.vertical, 8)
                                .background(Color.white.opacity(0.08))
                                .clipShape(Capsule())
                        }
                    }
                }

                // 10-band EQ
                VStack(alignment: .leading, spacing: 10) {
                    Text("10-Band Equalizer").font(.headline)
                    HStack(spacing: 8) {
                        ForEach(0..<10, id: \.self) { i in
                            VStack(spacing: 6) {
                                Text(String(format: "%+.0f", appState.audioFx.eq[i]))
                                    .font(.caption2.monospacedDigit())
                                    .foregroundColor(.secondary)
                                Slider(
                                    value: Binding(
                                        get: { Double(appState.audioFx.eq[i]) },
                                        set: { val in
                                            var next = appState.audioFx
                                            next.eq[i] = Float(val)
                                            next.enabled = true
                                            appState.applyAudioFx(next)
                                        }
                                    ),
                                    in: -12...12
                                )
                                .rotationEffect(.degrees(-90))
                                .frame(width: 110, height: 28)
                                .frame(width: 30, height: 110)
                                Text(freqLabels[i]).font(.caption2).foregroundColor(.secondary)
                            }
                            .frame(maxWidth: .infinity)
                        }
                    }
                    .padding(16)
                    .background(appState.theme.surface(amoled: appState.amoledEnabled))
                    .clipShape(RoundedRectangle(cornerRadius: 16))
                }

                // Spatial & Tone controls
                VStack(spacing: 14) {
                    fxSlider("Bass Boost", value: floatBinding(\.bass), range: 0...12, unit: " dB")
                    fxSlider("Stereo Width", value: floatBinding(\.width), range: 0...2.5, unit: "x")
                    fxSlider("Reverb Mix", value: floatBinding(\.reverbMix), range: 0...1, unit: "")
                    fxSlider("Reverb Room", value: floatBinding(\.reverbRoom), range: 0...1, unit: "")
                    Toggle("8D Auto-Pan", isOn: binding(\.pan8DEnabled))
                    if appState.audioFx.pan8DEnabled {
                        fxSlider("8D Speed (period)", value: floatBinding(\.pan8DPeriod), range: 2...20, unit: " s")
                    }
                    Toggle("Volume Normalizer", isOn: binding(\.normalizeEnabled))
                }
                .padding(16)
                .background(appState.theme.surface(amoled: appState.amoledEnabled))
                .clipShape(RoundedRectangle(cornerRadius: 16))
            }
            .padding(18)
            .padding(.bottom, 90)
        }
        .navigationTitle("Audio FX")
    }

    private func binding<T>(_ keyPath: WritableKeyPath<AudioFxState, T>) -> Binding<T> {
        Binding(
            get: { appState.audioFx[keyPath: keyPath] },
            set: { val in
                var next = appState.audioFx
                next[keyPath: keyPath] = val
                appState.applyAudioFx(next)
            }
        )
    }

    private func floatBinding(_ keyPath: WritableKeyPath<AudioFxState, Float>) -> Binding<Double> {
        Binding(
            get: { Double(appState.audioFx[keyPath: keyPath]) },
            set: { val in
                var next = appState.audioFx
                next[keyPath: keyPath] = Float(val)
                next.enabled = true
                appState.applyAudioFx(next)
            }
        )
    }

    private func fxSlider(_ label: String, value: Binding<Double>, range: ClosedRange<Double>, unit: String) -> some View {
        VStack(spacing: 4) {
            HStack {
                Text(label).font(.subheadline)
                Spacer()
                Text(String(format: "%.1f%@", value.wrappedValue, unit))
                    .font(.caption.monospacedDigit())
                    .foregroundColor(.secondary)
            }
            Slider(value: value, in: range).tint(appState.theme.accent)
        }
    }
}
