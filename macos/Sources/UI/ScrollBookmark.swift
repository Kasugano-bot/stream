import SwiftUI

/// Mounted inside the scroll document. Record numbers without involving
/// SwiftUI observation, then restore only after the new clip view has laid out.
struct ScrollBookmark: NSViewRepresentable {
    let position: RoomPosition

    func makeNSView(context: Context) -> Marker { Marker(frame: .zero) }
    func updateNSView(_ view: Marker, context: Context) { view.bind(position) }
    static func dismantleNSView(_ view: Marker, coordinator: ()) { view.detach() }

    final class Marker: NSView {
        private var position: RoomPosition?
        private weak var clip: NSClipView?
        private var attachment: Task<Void, Never>?
        override func hitTest(_ point: NSPoint) -> NSView? { nil }

        func bind(_ value: RoomPosition) {
            guard position !== value else { return }
            detach()
            position = value
            if window != nil { attach() }
        }

        override func viewDidMoveToWindow() {
            super.viewDidMoveToWindow()
            if window == nil { detach() } else { attach() }
        }

        override func viewWillMove(toWindow newWindow: NSWindow?) {
            if newWindow == nil { remember() }
            super.viewWillMove(toWindow: newWindow)
        }

        override func viewWillMove(toSuperview newSuperview: NSView?) {
            if newSuperview == nil { remember() }
            super.viewWillMove(toSuperview: newSuperview)
        }

        func detach() {
            remember()
            attachment?.cancel()
            attachment = nil
            clip = nil
        }

        private func attach() {
            detach()
            guard let position else { return }
            attachment = Task { @MainActor [weak self] in
                await Task.yield()
                guard !Task.isCancelled, let self, self.window != nil,
                    let scroll = self.enclosingScrollView, let document = scroll.documentView
                else { return }
                let clip = scroll.contentView
                self.clip = clip
                scroll.layoutSubtreeIfNeeded()
                let bounds = document.bounds
                if position.offset > 0 && bounds.height > clip.bounds.height {
                    let differentWidth = abs(bounds.width - position.width) > 2
                    let target =
                        differentWidth && position.height > 0
                        ? position.offset * bounds.height / position.height : position.offset
                    clip.scroll(to: NSPoint(x: 0, y: min(target, bounds.height - clip.bounds.height)))
                    scroll.reflectScrolledClipView(clip)
                }
            }
        }

        private func remember() {
            guard let position, window != nil, let clip, let view = clip.documentView,
                view.bounds.height > clip.bounds.height, clip.bounds.height > 0
            else { return }
            position.offset = max(0, clip.documentVisibleRect.minY)
            position.height = view.bounds.height
            position.width = view.bounds.width
        }
    }
}
