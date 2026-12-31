import AVKit

/// Live sources have no seek bar. System PiP owns the same player/layer;
/// opening a floating window must never create a second download or decoder.
@MainActor
final class PictureBridge: NSObject, @preconcurrency AVPictureInPictureControllerDelegate,
    @preconcurrency AVPictureInPictureSampleBufferPlaybackDelegate
{
    private weak var owner: Player?
    private var controller: AVPictureInPictureController?
    private var returning = false
    init?(owner: Player, layer: CALayer) {
        self.owner = owner
        super.init()
        let source: AVPictureInPictureController.ContentSource
        if let display = layer as? AVSampleBufferDisplayLayer {
            source = .init(sampleBufferDisplayLayer: display, playbackDelegate: self)
        } else if let movie = layer as? AVPlayerLayer {
            source = .init(playerLayer: movie)
        } else {
            return nil
        }
        let pip = AVPictureInPictureController(contentSource: source)
        pip.requiresLinearPlayback = true
        pip.delegate = self
        controller = pip
    }

    @discardableResult func start() -> Bool {
        guard let controller, controller.isPictureInPicturePossible else {
            owner?.message("画中画暂不可用，请等待画面出现")
            return false
        }
        returning = false
        controller.startPictureInPicture()
        return true
    }
    func stop() {
        returning = true
        controller?.stopPictureInPicture()
    }
    func detach() {
        controller?.delegate = nil
        controller?.stopPictureInPicture()
        controller?.contentSource = nil
        controller = nil
        owner = nil
    }
    func invalidate() { controller?.invalidatePlaybackState() }
    func pictureInPictureControllerDidStartPictureInPicture(_ controller: AVPictureInPictureController) {
        owner?.pipChanged(true)
    }
    func pictureInPictureControllerDidStopPictureInPicture(_ controller: AVPictureInPictureController) {
        if returning { owner?.pipChanged(false) } else { owner?.pipClosedByUser() }
    }
    func pictureInPictureController(
        _ controller: AVPictureInPictureController, failedToStartPictureInPictureWithError error: Error
    ) {
        owner?.pipChanged(false)
        owner?.message("未能打开系统画中画")
    }
    func pictureInPictureController(
        _ controller: AVPictureInPictureController,
        restoreUserInterfaceForPictureInPictureStopWithCompletionHandler completionHandler: @escaping (Bool) -> Void
    ) {
        returning = true
        owner?.onReturn?()
        completionHandler(owner != nil)
    }
    func pictureInPictureController(_ controller: AVPictureInPictureController, setPlaying playing: Bool) {
        if let owner, owner.active != playing { owner.toggle() }
    }
    func pictureInPictureControllerTimeRangeForPlayback(_ controller: AVPictureInPictureController) -> CMTimeRange {
        CMTimeRange(start: .zero, duration: .positiveInfinity)
    }
    func pictureInPictureControllerIsPlaybackPaused(_ controller: AVPictureInPictureController) -> Bool {
        owner?.active != true
    }
    func pictureInPictureController(
        _ controller: AVPictureInPictureController, didTransitionToRenderSize newRenderSize: CMVideoDimensions
    ) {}
    func pictureInPictureController(
        _ controller: AVPictureInPictureController, skipByInterval skipInterval: CMTime,
        completion: @escaping () -> Void
    ) {
        completion()
    }
}
