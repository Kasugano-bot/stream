import SwiftUI

struct FollowsView: View {
    @Environment(Store.self) private var store
    @Environment(\.palette) private var theme
    private var rows: [Room] {
        let id = store.groupID
        let groups = store.library.groups
        let group = groups.first { $0.id == id }
        return store.library.follows
            .filter { room in
                if let state = store.followState, room.status != state { return false }
                if id == "-" { return !groups.contains { $0.keys.contains(room.id) } }
                return group?.keys.contains(room.id) ?? true
            }
            .sorted {
                if $0.isPinned != $1.isPinned { return $0.isPinned }
                return $0.status.rank < $1.status.rank
            }
    }
    var body: some View {
        let compact = store.library.settings.compact
        let follows = store.library.follows
        let items = rows
        VStack(spacing: 16) {
            Header(title: "关注") {
                if store.refreshing { ProgressView().controlSize(.small) }
                Glyph(compact ? "square.grid.2x2" : "list.bullet", compact ? "切换到网格" : "切换到列表") {
                    store.library.settings.compact.toggle()
                }
                Glyph("folder.badge.gearshape", "管理分组") { store.sheet = .groups }
                Glyph("arrow.clockwise", "刷新状态   ⌘R", action: store.refresh)
            }
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    Chip("全部关注 \(follows.count)", active: store.groupID.isEmpty) { store.groupID = "" }
                    ForEach(store.library.groups) { group in
                        Chip("\(group.name) \(group.keys.count)", active: store.groupID == group.id) {
                            store.groupID = group.id
                        }
                    }
                    Chip("未分组", active: store.groupID == "-") { store.groupID = "-" }
                    Glyph("plus", "新建分组", size: 13) { store.sheet = .groups }
                }
            }
            HStack(spacing: 18) {
                ForEach([nil] + LiveState.allCases.map(Optional.some), id: \.self) { stage in
                    Button(stage?.title ?? "全部") { store.followState = stage }
                        .buttonStyle(TapStyle())
                        .font(.system(size: 14, weight: stage == store.followState ? .semibold : .regular))
                        .foregroundStyle(stage == store.followState ? theme.accent : theme.secondary)
                }
                Spacer()
                Text("\(items.count) 位主播").font(.callout).foregroundStyle(theme.secondary)
            }
            .padding(.horizontal, 4)
            if follows.isEmpty {
                Placeholder(symbol: "heart", title: "还没有关注的主播", label: "搜索主播", action: store.search)
            } else if items.isEmpty {
                Placeholder(symbol: "person.2", title: "暂无匹配的主播", label: "查看全部关注") {
                    store.followState = nil; store.groupID = ""
                }
            } else {
                ScrollView {
                    RoomGrid(items: items, compact: compact).padding(.bottom, 20)
                        .background(ScrollBookmark(position: store.followsPosition))
                }
                .id(store.groupID + (store.followState?.rawValue ?? ""))
            }
        }
        .task(id: store.library.settings.refreshInterval) {
            let interval = store.library.settings.refreshInterval
            guard !store.testing, interval > 0 else { return }
            store.refreshFollows(manual: false)
            while !Task.isCancelled {
                do { try await Task.sleep(for: .seconds(interval)) } catch { return }
                if store.window?.occlusionState.contains(.visible) == true { store.refreshFollows(manual: false) }
            }
        }
    }
}

struct GroupsView: View {
    @Environment(Store.self) private var store
    @Environment(\.palette) private var theme
    @LocalState private var draft = FollowGroup(name: "")
    @LocalState private var filter = ""
    @LocalState private var issue = ""
    @LocalState private var deleting: FollowGroup?
    private func select(_ value: FollowGroup) { draft = value; filter = ""; issue = "" }
    var body: some View {
        HStack(alignment: .top, spacing: 20) {
            VStack(spacing: 12) {
                Button("新建分组", systemImage: "plus") { select(FollowGroup(name: "")) }.controlSize(.large)
                ScrollView {
                    ForEach(store.library.groups) { group in
                        HStack(spacing: 8) {
                            Button {
                                select(group)
                            } label: {
                                VStack(alignment: .leading, spacing: 4) {
                                    Text(group.name).font(.headline).lineLimit(1)
                                    Text("\(group.keys.count) 位主播").foregroundStyle(theme.secondary).font(.caption)
                                }
                                .frame(maxWidth: .infinity, alignment: .leading)
                            }
                            .buttonStyle(TapStyle())
                            Glyph("trash", "删除分组", size: 13) { deleting = group }
                        }
                        .padding(10)
                        .background(
                            group.id == draft.id ? theme.selected : theme.surface,
                            in: RoundedRectangle(cornerRadius: 12))
                    }
                }
            }
            .frame(width: 184)
            Divider()
            VStack(spacing: 12) {
                TextField("分组名称", text: $draft.name).textFieldStyle(.roundedBorder).controlSize(.large)
                TextField("搜索主播、房间号或平台", text: $filter).textFieldStyle(.roundedBorder)
                ScrollView {
                    LazyVStack(alignment: .leading) {
                        ForEach(
                            store.library.follows.filter {
                                filter.isEmpty
                                    || ($0.platform.title + $0.roomId + $0.name)
                                        .localizedCaseInsensitiveContains(filter)
                            }
                        ) { item in
                            Toggle(
                                isOn: Binding(
                                    get: { draft.keys.contains(item.id) },
                                    set: { value in
                                        if value { draft.keys.insert(item.id) } else { draft.keys.remove(item.id) }
                                    })
                            ) {
                                HStack {
                                    Artwork(item.streamerAvatar, pixels: 60, symbol: "person.fill")
                                        .frame(width: 28, height: 28).clipShape(Circle())
                                    Text(item.name).lineLimit(1)
                                    Spacer()
                                    Text(item.platform.short).foregroundStyle(theme.secondary)
                                }
                            }
                            .toggleStyle(.checkbox).padding(.vertical, 3)
                        }
                        if store.library.follows.isEmpty { Text("可稍后添加主播").foregroundStyle(theme.secondary) }
                    }
                    .padding(4)
                }
                if !issue.isEmpty { Text(issue).foregroundStyle(.orange) }
                HStack {
                    Text("已选 \(draft.keys.count) 位").foregroundStyle(.secondary)
                    Spacer()
                    Button("保存") {
                        do {
                            try store.library.saveGroup(draft)
                            issue = ""
                            store.notify("已保存分组")
                        } catch { issue = error.localizedDescription }
                    }
                    .buttonStyle(.borderedProminent).disabled(draft.name.trimmed.isEmpty)
                }
            }
        }
        .confirmationDialog(
            "删除分组「\(deleting?.name ?? "")」？",
            isPresented: Binding(get: { deleting != nil }, set: { if !$0 { deleting = nil } }), presenting: deleting
        ) { group in
            Button("删除分组", role: .destructive) {
                store.library.groups.removeAll { $0.id == group.id }
                if draft.id == group.id { select(FollowGroup(name: "")) }
                if store.groupID == group.id { store.groupID = "" }
            }
        } message: { _ in
            Text("不会取消关注或影响其他分组。")
        }
    }
}

struct CategoryView: View {
    @Environment(Store.self) private var store
    @Environment(\.palette) private var theme
    private func starred(_ item: Category) -> Bool { store.library.favorites.contains(where: { $0.id == item.id }) }
    var body: some View {
        @Bindable var model = store.categories
        VStack(spacing: 16) {
            if let selected = store.category {
                Header(title: selected.name, back: store.back) {
                    Text(selected.platform.title).foregroundStyle(.secondary)
                    Glyph(starred(selected) ? "star.fill" : "star", starred(selected) ? "取消收藏" : "收藏分区") {
                        store.toggleFavorite(selected)
                    }
                    .foregroundStyle(starred(selected) ? Color.orange : Color.primary)
                    Glyph("arrow.clockwise", "刷新", action: store.refresh)
                }
                FeedView(feed: store.categoryRooms)
            } else {
                Header(title: "分区") {
                    TextField("筛选分区", text: $model.filter).textFieldStyle(.roundedBorder).controlSize(.large)
                        .frame(maxWidth: 234)
                    Glyph("arrow.clockwise", "刷新分区", action: store.refresh).disabled(model.favorites)
                }
                ServicesBar(selected: model.favorites ? nil : model.service, first: "收藏", symbol: "star") { p in
                    model.favorites = p == nil
                    model.filter = ""
                    if let p { model.service = p; model.load(in: store) }
                }
                if model.favorites {
                    tiles(store.library.favorites)
                } else if model.working {
                    ProgressView("正在加载分区…").frame(maxHeight: .infinity)
                } else if !model.error.isEmpty {
                    Placeholder(
                        symbol: "square.grid.2x2", title: "暂无分区", detail: model.error, label: "重试",
                        action: store.refresh)
                } else {
                    let parents = model.list.map(\.parentName).unique()
                    HStack(alignment: .top, spacing: 18) {
                        if parents.count > 1 && model.filter.isEmpty {
                            ScrollView {
                                LazyVStack(spacing: 5) {
                                    ForEach(parents, id: \.self) { name in
                                        Button {
                                            model.parent = name
                                        } label: {
                                            Text(name.or("其他"))
                                                .font(
                                                    .system(
                                                        size: 14, weight: name == model.parent ? .semibold : .regular)
                                                )
                                                .foregroundStyle(
                                                    name == model.parent ? theme.accentText : theme.secondary
                                                )
                                                .frame(maxWidth: .infinity).padding(.vertical, 12)
                                                .background(
                                                    model.parent == name ? theme.selected : .clear,
                                                    in: RoundedRectangle(cornerRadius: 12))
                                        }
                                        .buttonStyle(TapStyle())
                                    }
                                }
                            }
                            .frame(width: 112)
                        }
                        tiles(
                            model.list.filter {
                                !model.filter.isEmpty || parents.count <= 1 || model.parent == $0.parentName
                            }
                        )
                        .id(model.service.id + model.parent)
                    }
                }
            }
        }
    }
    @ViewBuilder private func tiles(_ list: [Category]) -> some View {
        let query = store.categories.filter.trimmed
        let filtered = list.filter { query.isEmpty || $0.name.localizedCaseInsensitiveContains(query) }
        if filtered.isEmpty {
            Placeholder(
                symbol: query.isEmpty ? "star" : "magnifyingglass", title: query.isEmpty ? "暂无收藏分区" : "暂无匹配的分区",
                detail: query.isEmpty ? "点击分区右上角的星标即可收藏。" : "")
        } else {
            let saved = Set(store.library.favorites.map(\.id))
            ScrollView {
                LazyVGrid(columns: [GridItem(.adaptive(minimum: 128, maximum: 210), spacing: 12)], spacing: 12) {
                    ForEach(filtered) { item in
                        Button {
                            store.enter(item)
                        } label: {
                            VStack(spacing: 9) {
                                if item.iconUrl.isEmpty {
                                    Text(String(item.name.prefix(1))).font(.title2.bold())
                                        .foregroundStyle(theme.accentText)
                                        .frame(width: 64, height: 64)
                                        .background(theme.selected, in: RoundedRectangle(cornerRadius: 16))
                                } else {
                                    Artwork(item.iconUrl, pixels: 152, symbol: "square.grid.2x2.fill")
                                        .frame(width: 64, height: 64).clipShape(RoundedRectangle(cornerRadius: 15))
                                }
                                Text(item.name).font(.headline).lineLimit(1)
                                if store.categories.favorites {
                                    Text(item.platform.short).font(.caption).foregroundStyle(.secondary)
                                }
                            }
                            .padding(.horizontal, 10).padding(.vertical, 16).frame(maxWidth: .infinity)
                            .background(theme.surface, in: RoundedRectangle(cornerRadius: 16))
                        }
                        .buttonStyle(TapStyle())
                        .overlay(alignment: .topTrailing) {
                            let active = saved.contains(item.id)
                            Glyph(active ? "star.fill" : "star", active ? "取消收藏" : "收藏分区", size: 13) {
                                store.toggleFavorite(item)
                            }
                            .foregroundStyle(active ? .orange : theme.secondary).padding(3)
                        }
                        .help(item.name)
                    }
                }
                .padding(.bottom, 20)
            }
        }
    }
}
