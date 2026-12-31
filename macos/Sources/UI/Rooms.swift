import SwiftUI

struct RoomActions: View {
    let room: Room
    @Environment(Store.self) private var store
    var body: some View {
        if let current = store.library.followed(room) {
            Button(current.isPinned ? "取消置顶" : "置顶主播", systemImage: current.isPinned ? "pin.slash" : "pin") {
                store.pin(room)
            }
            Menu("选择分组", systemImage: "folder") {
                ForEach(store.library.groups) { group in
                    Button(
                        group.name, systemImage: group.keys.contains(current.id) ? "checkmark.circle.fill" : "circle"
                    ) {
                        store.assign(room, group.id)
                    }
                }
                Divider()
                Button("管理分组", systemImage: "folder.badge.plus") { store.sheet = .groups }
            }
            Button("取消关注", systemImage: "heart.slash", role: .destructive) { store.library.toggle(room) }
        } else {
            Button("关注主播", systemImage: "heart") { store.library.toggle(room) }
        }
        Divider()
        Button("复制房间号", systemImage: "number") { store.copy(room.roomId) }
        Button("复制直播间链接", systemImage: "doc.on.doc") { store.copy(room.address) }
        if let url = room.address.https {
            Link(destination: url) { Label("在浏览器中打开", systemImage: "safari") }
        }
    }
}
struct RoomTag: View {
    let room: Room
    var compact = false
    var body: some View {
        HStack(spacing: 4) {
            HStack(spacing: 4) {
                if room.isPinned { Image(systemName: "pin.fill") }
                Circle().fill(room.status == .live ? Color(rgb: 0x61e3a5) : room.status == .replay ? .orange : .gray)
                    .frame(width: 6, height: 6)
                Text(room.status.title)
            }
            .padding(.horizontal, 7).padding(.vertical, 4)
            .background(.black.opacity(0.64), in: Capsule())
            if !compact {
                Spacer(minLength: 0)
                HStack(spacing: 4) {
                    ServiceDot(service: room.platform)
                    Text(room.platform.short)
                }
                .padding(.horizontal, 7).padding(.vertical, 4)
                .background(.black.opacity(0.64), in: Capsule())
            }
        }
        .font(.system(size: 11, weight: .semibold)).foregroundStyle(.white).lineLimit(1)
    }
}
struct RoomCard: View {
    let room: Room
    var compact: Bool
    @Environment(Store.self) private var store
    @Environment(\.palette) private var theme
    @LocalState private var hover = false
    var body: some View {
        Button {
            store.open(room)
        } label: {
            Group {
                if compact { row } else { card }
            }
            .background(theme.surface, in: RoundedRectangle(cornerRadius: 16))
            .clipShape(RoundedRectangle(cornerRadius: 16))
            .overlay {
                RoundedRectangle(cornerRadius: 16)
                    .strokeBorder(hover ? theme.accent.opacity(0.68) : theme.line, lineWidth: hover ? 1.6 : 0.7)
            }
        }
        .buttonStyle(TapStyle())
        .onHover { hover = $0 }
        .contextMenu { RoomActions(room: room) }
        .accessibilityLabel("\(room.platform.short)，\(room.name)，\(room.status.title)，\(room.subtitle)")
        .help(room.subtitle)
    }
    private var row: some View {
        HStack(spacing: 14) {
            Artwork(room.coverUrl.or(room.streamerAvatar), pixels: 248).frame(width: 118, height: 66)
                .clipShape(RoundedRectangle(cornerRadius: 10))
                .overlay(alignment: .topLeading) { RoomTag(room: room, compact: true).padding(5) }
            VStack(alignment: .leading, spacing: 6) {
                HStack(spacing: 6) {
                    ServiceDot(service: room.platform); Text(room.name).font(.headline)
                }
                Text(room.subtitle).foregroundStyle(theme.secondary)
            }
            Spacer()
            VStack(alignment: .trailing, spacing: 6) {
                Text(room.areaName.or(room.platform.short)).foregroundStyle(theme.secondary)
                if room.viewerCount > 0 { Label(room.viewerCount.viewers, systemImage: "person.2").font(.caption) }
            }
            Image(systemName: "chevron.forward").font(.caption).foregroundStyle(.tertiary)
        }
        .lineLimit(1).padding(.vertical, 8).padding(.leading, 9).padding(.trailing, 16)
    }
    private var card: some View {
        VStack(alignment: .leading, spacing: 0) {
            Color.clear.aspectRatio(16.0 / 9, contentMode: .fit)
                .overlay { Artwork(room.coverUrl.or(room.streamerAvatar)) }.clipped()
                .overlay(alignment: .bottom) {
                    LinearGradient(colors: [.clear, .black.opacity(0.66)], startPoint: .top, endPoint: .bottom)
                        .frame(height: 46)
                }
                .overlay(alignment: .topLeading) { RoomTag(room: room).padding(9) }
                .overlay(alignment: .bottom) {
                    HStack(spacing: 8) {
                        Text(room.areaName.or(room.platform.short)).lineLimit(1)
                        Spacer()
                        if room.viewerCount > 0 && room.status != .offline {
                            HStack(spacing: 4) {
                                Image(systemName: "flame.fill").foregroundStyle(Color(rgb: 0xffa466))
                                Text(room.viewerCount.viewers)
                            }
                            .padding(.horizontal, 6).padding(.vertical, 3)
                            .background(.black.opacity(0.45), in: Capsule()).fixedSize()
                        }
                    }
                    .font(.system(size: 11, weight: .medium)).foregroundStyle(.white)
                    .padding(.horizontal, 11).padding(.bottom, 8)
                }
                .overlay {
                    if hover {
                        Image(systemName: "play.fill").font(.title3).foregroundStyle(.white)
                            .frame(width: 42, height: 42).background(.black.opacity(0.48), in: Circle())
                    }
                }
            HStack(spacing: 10) {
                Artwork(room.streamerAvatar, pixels: 80, symbol: "person.fill").frame(width: 33, height: 33)
                    .clipShape(Circle())
                VStack(alignment: .leading, spacing: 4) {
                    Text(room.subtitle).font(.system(size: 14, weight: .semibold))
                    Text(room.name).font(.system(size: 12)).foregroundStyle(theme.secondary)
                }
                .lineLimit(1)
                Spacer(minLength: 0)
            }
            .padding(12)
        }
    }
}

struct RoomGrid: View {
    let items: [Room]
    var compact = false
    var body: some View {
        LazyVGrid(
            columns: [compact ? GridItem(.flexible()) : GridItem(.adaptive(minimum: 220, maximum: 380), spacing: 14)],
            alignment: .leading, spacing: compact ? 9 : 15
        ) {
            ForEach(items) { item in RoomCard(room: item, compact: compact) }
        }
        .padding(.horizontal, 1)
    }
}

struct FeedView: View {
    let feed: Feed
    var liveOnly = false
    @Environment(Store.self) private var store
    var body: some View {
        let rows = liveOnly ? feed.items.filter { $0.status == .live } : feed.items
        Group {
            if rows.isEmpty && feed.working {
                ProgressView("正在加载直播…").frame(maxWidth: .infinity, maxHeight: .infinity)
            } else if rows.isEmpty && !feed.more {
                Placeholder(
                    symbol: "play.tv", title: feed.failures.isEmpty ? "暂无匹配的直播" : "暂时无法加载",
                    detail: feed.error, label: "重新加载", action: store.refresh)
            } else {
                ScrollView {
                    RoomGrid(items: rows).background(ScrollBookmark(position: feed.position))
                    HStack {
                        if feed.working {
                            ProgressView().controlSize(.small); Text("正在加载其他平台").foregroundStyle(.secondary)
                        } else {
                            if !feed.failures.isEmpty {
                                Button("\(feed.failures.count) 个平台暂不可用，重试") { feed.load(in: store, retry: true) }
                                    .help(feed.error)
                            }
                            if feed.more {
                                Button("加载更多", systemImage: "chevron.down") { feed.load(in: store) }.controlSize(.large)
                            }
                        }
                    }
                    .padding(.vertical, 18)
                }
                .id(feed.version)
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }
}
struct DiscoverView: View {
    var compact = false
    @Environment(Store.self) private var store
    var body: some View {
        VStack(spacing: 16) {
            Header(title: "流光直播", mark: compact) {
                SearchBar()
                Glyph("arrow.clockwise", "刷新   ⌘R", action: store.refresh)
            }
            ServicesBar(selected: store.selectedPlatform) { p in
                if store.selectedPlatform == p { return }
                store.selectedPlatform = p
                store.discovery.show(in: store, service: p)
            }
            FeedView(feed: store.discovery).onAppear { store.ensureDiscovery() }
        }
    }
}
struct SearchView: View {
    @Environment(Store.self) private var store
    @Environment(\.palette) private var theme
    @FocusState private var focus: Bool
    var body: some View {
        @Bindable var store = store
        VStack(alignment: .leading, spacing: 16) {
            HStack(spacing: 10) {
                Glyph("chevron.backward", "返回", action: store.back)
                HStack(spacing: 9) {
                    Image(systemName: "magnifyingglass").foregroundStyle(.secondary)
                    TextField("主播、房间号或链接", text: $store.searchText).focused($focus)
                        .textFieldStyle(.plain).onSubmit { store.submit() }
                        .onChange(of: store.searchText) { _, value in if value.trimmed.isEmpty { store.results.clear() }
                        }
                    if !store.searchText.isEmpty {
                        Glyph("xmark.circle.fill", "清空", size: 12) {
                            store.searchText = ""; focus = true
                        }
                    }
                    Glyph("doc.on.clipboard", "粘贴", size: 14) {
                        if let text = NSPasteboard.general.string(forType: .string) { store.searchText = text }
                    }
                }
                .padding(.horizontal, 12).frame(height: 39).background(theme.inset, in: Capsule())
                Button("搜索") { store.submit() }.controlSize(.large).buttonStyle(.borderedProminent)
                Button("直达") { store.submit(direct: true) }.controlSize(.large).help("按所选平台直达房间，未选择时使用默认平台")
            }
            .frame(height: 44)
            HStack(spacing: 14) {
                ServicesBar(selected: store.searchService, first: "全部", symbol: "") { selected in
                    store.searchService = selected
                    if !store.searchText.trimmed.isEmpty { store.submit() }
                }
                Toggle("仅看直播", isOn: $store.liveOnly).toggleStyle(.switch).controlSize(.small).fixedSize()
            }
            if !store.results.scopes.isEmpty {
                HStack(spacing: 12) {
                    ForEach([Service.douyin, .kuaishou]) { p in
                        if let text = store.results.scopes[p],
                            let url = Endpoint.officialSearch(p, keyword: store.results.request.query)
                        {
                            Button {
                                store.sheet = .official(p, url)
                            } label: {
                                HStack(spacing: 5) {
                                    Text(text).foregroundStyle(theme.secondary)
                                    Text("官方搜索").foregroundStyle(theme.accent)
                                    Image(systemName: "arrow.up.right.square").foregroundStyle(theme.accent)
                                }
                                .lineLimit(1).font(.caption)
                            }
                            .buttonStyle(TapStyle())
                        }
                    }
                }
            }
            if store.results.request.query.isEmpty || store.searchText.isEmpty {
                if !store.library.searches.isEmpty {
                    HStack {
                        SectionHeading(title: "最近搜索")
                        Button("清空", systemImage: "trash") { store.library.searches.removeAll() }.buttonStyle(.plain)
                            .foregroundStyle(.secondary).fixedSize()
                    }
                    .padding(.top, 18)
                    ScrollView {
                        LazyVGrid(columns: [GridItem(.adaptive(minimum: 140), spacing: 10)], spacing: 10) {
                            ForEach(store.library.searches, id: \.self) { item in
                                HStack {
                                    Button {
                                        store.searchText = item; store.submit()
                                    } label: {
                                        Text(item).lineLimit(1).frame(maxWidth: .infinity, alignment: .leading)
                                    }
                                    .buttonStyle(TapStyle())
                                    Glyph("xmark", "移除记录", size: 10) { store.library.searches.removeAll { $0 == item } }
                                }
                                .padding(.leading, 14).padding(.trailing, 5).padding(.vertical, 4)
                                .background(theme.inset, in: Capsule())
                            }
                        }
                    }
                } else {
                    Placeholder(symbol: "magnifyingglass", title: "搜索主播或直达直播间", detail: "粘贴分享口令，或输入「平台名 房间号」直达")
                }
            } else {
                FeedView(feed: store.results, liveOnly: store.liveOnly)
            }
            Spacer(minLength: 0)
        }
        .onChange(of: store.searchFocus, initial: true) { _, _ in focus = true }
    }
}
