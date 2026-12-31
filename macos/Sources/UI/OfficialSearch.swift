import WebKit
import SwiftUI

/// Open only on an explicit click. Unauthenticated searches use an ephemeral
/// website store. Closing the sheet tears down the web view and all playback.
struct OfficialSearch: View {
    let service: Service
    let url: URL
    @Environment(Store.self) private var store
    @LocalState private var current = ""
    @LocalState private var error = ""
    @LocalState private var reload = 0
    @LocalState private var guest = WKWebsiteDataStore.nonPersistent()
    var body: some View {
        VStack(spacing: 12) {
            HStack {
                Label(URL(string: current)?.host ?? url.host ?? "", systemImage: "lock")
                Spacer()
                Button("重新搜索", systemImage: "arrow.clockwise") {
                    reload += 1; error = ""
                }
                if let room = Room.jump(current), room.platform == service {
                    Button("在流光中打开") { store.open(room) }.buttonStyle(.borderedProminent)
                }
            }
            LoginPage(
                platform: service,
                storage: store.accounts.active.contains(service) ? store.accounts.store(service) : guest,
                reload: reload, host: $current, issue: $error, startURL: url,
                selected: { link in
                    if let target = Room.jump(link.absoluteString) { store.open(target) }
                }
            )
            .clipShape(RoundedRectangle(cornerRadius: 12))
            Text(error.or("点击直播间链接可回到流光播放。平台可能要求先登录。")).font(.callout).foregroundStyle(.secondary)
        }
    }
}
