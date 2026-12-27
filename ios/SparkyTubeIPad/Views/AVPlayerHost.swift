import SwiftUI
import AVKit

/// Native AVPlayerViewController wrapper giving iPadOS Picture-in-Picture, AirPlay, and fullscreen controls.
struct AVPlayerHost: UIViewControllerRepresentable {
    let player: AVPlayer
    var showsControls: Bool = true
    var videoGravity: AVLayerVideoGravity = .resizeAspect

    func makeUIViewController(context: Context) -> AVPlayerViewController {
        let vc = AVPlayerViewController()
        vc.player = player
        vc.showsPlaybackControls = showsControls
        vc.videoGravity = videoGravity
        vc.allowsPictureInPicturePlayback = true
        vc.canStartPictureInPictureAutomaticallyFromInline = true
        vc.entersFullScreenWhenPlaybackBegins = false
        return vc
    }

    func updateUIViewController(_ vc: AVPlayerViewController, context: Context) {
        if vc.player !== player { vc.player = player }
        vc.showsPlaybackControls = showsControls
        vc.videoGravity = videoGravity
    }
}
