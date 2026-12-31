import Foundation
import Observation

/// Keep a lightweight position, never retain the feed's view or its thumbnails.
@MainActor final class RoomPosition {
    var offset: CGFloat = 0
    var height: CGFloat = 0
    var width: CGFloat = 0
}

@MainActor @Observable final class Feed {
    struct Request: Equatable {
        var service: Service?
        var query = ""
        var category: Category?
    }
    private struct Section: Sendable {
        var page = 1
        var cursor = ""
        var waiting = [Room]()
        var exhausted = false
        var error = ""
        var scope = ""
        var canLoad: Bool { !waiting.isEmpty || !exhausted }
    }
    private(set) var position = RoomPosition()
    var needsInitialLoad: Bool { sections.isEmpty && items.isEmpty && !working }
    var items = [Room]()
    private(set) var request = Request()
    var working = false
    var more = false
    var scopes = [Service: String]()
    var failures = [Service: String]()
    var version = UUID()
    @ObservationIgnored private var sections = [Service: Section]()
    @ObservationIgnored private var seen = Set<String>()
    @ObservationIgnored private var task: Task<Void, Never>?
    @ObservationIgnored private var token = UUID()
    var error: String {
        Service.allCases.compactMap { p in failures[p].map { p.short + " · " + $0 } }.joined(separator: "\n")
    }
    func clear() {
        task?.cancel()
        token = UUID()
        version = token
        items.removeAll()
        seen.removeAll()
        sections.removeAll()
        position = RoomPosition()
        failures.removeAll()
        scopes.removeAll()
        request = Request()
        more = false
        working = false
    }
    // Match Android's platform order, alternating one card per platform.
    // Only the current, still-loading page changes as slower responses arrive.
    static func combine(_ pages: [Service: [Room]], search: Bool) -> [Room] {
        let lists = Service.allCases.compactMap { pages[$0] }
        var used = Set<String>(), result = [Room]()
        for n in 0..<(lists.map(\.count).max() ?? 0) {
            for list in lists where n < list.count {
                let row = list[n]
                if used.insert(row.id).inserted { result.append(row) }
            }
        }
        return search ? result.sorted { $0.status.rank < $1.status.rank } : result
    }
    func show(
        in store: Store, service: Service? = nil, query: String = "", category: Category? = nil, refresh: Bool = false
    ) {
        clear()
        request = Request(service: service, query: query, category: category)
        for p in service.map({ [$0] }) ?? Service.allCases { sections[p] = Section() }
        load(in: store, refresh: refresh)
    }
    func load(in store: Store, refresh: Bool = false, retry: Bool = false) {
        guard !working, items.count < 1200 else { return }
        let platforms = Service.allCases.filter { service in
            guard let section = sections[service], section.canLoad else { return false }
            return retry ? !section.error.isEmpty : section.error.isEmpty
        }
        guard !platforms.isEmpty else { return }
        working = true
        let stamp = UUID()
        token = stamp
        let perPage = platforms.count == 1 ? 48 : 6
        let options = request
        task = Task { [weak self] in
            guard let self else { return }
            let endpoints = await store.accounts.endpoints(Set(platforms))
            guard token == stamp, !Task.isCancelled else { return }
            await withTaskGroup(of: (Service, Section).self) { group in
                for p in platforms {
                    guard let endpoint = endpoints[p], let current = self.sections[p] else { continue }
                    let existing = self.seen
                    group.addTask {
                        var part = current
                        part.error = ""
                        if part.waiting.isEmpty && !part.exhausted {
                            do {
                                let page: Page
                                if part.page == 1 && options.query.isEmpty && options.category == nil {
                                    page = try await CatalogCache.shared.popular(endpoint, refresh: refresh)
                                } else {
                                    page = try await endpoint.rooms(
                                        page: part.page, cursor: part.cursor,
                                        category: options.category, search: options.query)
                                }
                                part.waiting = page.items.filter { !existing.contains($0.id) }
                                part.page += 1
                                part.cursor = page.next
                                part.scope = page.scope
                                part.exhausted = page.exhausted || part.waiting.isEmpty
                            } catch { part.error = error.localizedDescription }
                        }
                        return (p, part)
                    }
                }
                let earlier = self.items
                var pages = [Service: [Room]]()
                var budget = 1200 - earlier.count
                for await (p, section) in group {
                    guard stamp == self.token, !Task.isCancelled else { group.cancelAll(); return }
                    let rows = Array(section.waiting.prefix(min(perPage, budget)))
                    var next = section
                    next.waiting.removeFirst(rows.count)
                    self.sections[p] = next
                    self.scopes[p] = section.scope.isEmpty ? nil : section.scope
                    self.failures[p] = section.error.isEmpty ? nil : section.error
                    if !rows.isEmpty {
                        self.seen.formUnion(rows.map(\.id))
                        budget -= rows.count
                        pages[p] = rows
                        self.items = earlier + Self.combine(pages, search: !options.query.isEmpty)
                    }
                }
            }
            if stamp == token {
                more = items.count < 1200 && sections.values.contains(where: { $0.canLoad && $0.error.isEmpty })
                working = false
            }
        }
    }
}

@MainActor @Observable final class Categories {
    var service: Service = .bilibili
    var favorites = false
    var list = [Category]()
    var parent = ""
    var filter = ""
    var working = false
    var error = ""
    @ObservationIgnored private var task: Task<Void, Never>?
    @ObservationIgnored private var loaded: Service?
    func load(in store: Store, refresh: Bool = false) {
        guard !favorites, loaded != service || refresh || !error.isEmpty else { return }
        task?.cancel()
        let p = service
        loaded = service
        working = true
        list = []
        parent = ""
        filter = ""
        error = ""
        task = Task { [weak self] in
            guard let self else { return }
            do {
                let client = Endpoint(p, session: await store.accounts.access(p))
                let response = try await CatalogCache.shared.categories(client, refresh: refresh)
                try Task.checkCancellation()
                list = response
                parent = response.first?.parentName ?? ""
            } catch {
                if Task.isCancelled { return }
                self.error = error.localizedDescription
            }
            working = false
        }
    }
}
