import SwiftUI

// Name the property-wrapper type explicitly so CLT-only builds do not
// require Xcode's newer SwiftUI macro plugin.
typealias LocalState<Value> = SwiftUI.State<Value>

extension Color {
    init(rgb: Int) {
        self.init(
            .sRGB, red: Double((rgb >> 16) & 255) / 255, green: Double((rgb >> 8) & 255) / 255,
            blue: Double(rgb & 255) / 255)
    }
}
struct Palette {
    let dark: Bool
    let black: Bool
    let dynamic: Bool
    var accent: Color { dynamic ? Color(nsColor: .controlAccentColor) : Color(rgb: dark ? 0xbac3ff : 0x3e4ade) }
    var accentText: Color { dynamic ? accent : Color(rgb: dark ? 0xe0e2ff : 0x050f5c) }
    var selected: Color { dynamic ? accent.opacity(dark ? 0.23 : 0.16) : Color(rgb: dark ? 0x2734be : 0xe0e2ff) }
    var background: Color { black ? .black : Color(rgb: dark ? 0x0e111a : 0xf8f9ff) }
    var surface: Color { black ? Color(rgb: 0x111111) : Color(rgb: dark ? 0x1a1e28 : 0xffffff) }
    var inset: Color { black ? Color(rgb: 0x1d1d1d) : Color(rgb: dark ? 0x232735 : 0xecedf8) }
    var rail: Color { black ? .black : Color(rgb: dark ? 0x141721 : 0xf2f3fd) }
    var secondary: Color { Color(rgb: dark ? 0xb4b9cd : 0x555a6b) }
    var line: Color { Color.primary.opacity(dark ? 0.12 : 0.07) }
}
private struct PaletteKey: EnvironmentKey {
    static let defaultValue = Palette(dark: false, black: false, dynamic: false)
}
extension EnvironmentValues {
    var palette: Palette {
        get { self[PaletteKey.self] }
        set { self[PaletteKey.self] = newValue }
    }
}

struct TapStyle: ButtonStyle {
    @Environment(\.isEnabled) var enabled
    func makeBody(configuration: Configuration) -> some View {
        configuration.label.contentShape(Rectangle()).opacity(!enabled ? 0.35 : configuration.isPressed ? 0.62 : 1)
    }
}
struct Glyph: View {
    let symbol: String
    let title: String
    var size: CGFloat
    let action: () -> Void
    @LocalState private var hover = false
    init(_ symbol: String, _ title: String, size: CGFloat = 16, action: @escaping () -> Void) {
        self.symbol = symbol
        self.title = title
        self.size = size
        self.action = action
    }
    var body: some View {
        Button(action: action) {
            Image(systemName: symbol).font(.system(size: size, weight: .medium))
                .frame(width: size + 18, height: size + 18)
                .background(.primary.opacity(hover ? 0.09 : 0), in: Circle())
        }
        .buttonStyle(TapStyle()).onHover { hover = $0 }.accessibilityLabel(title).help(title)
    }
}
struct ServiceDot: View {
    let service: Service
    var diameter: CGFloat = 8
    var body: some View {
        Circle().fill(Color(rgb: service.brand)).frame(width: diameter, height: diameter)
            .overlay { Circle().strokeBorder(.primary.opacity(0.10), lineWidth: 0.6) }
            .accessibilityHidden(true)
    }
}
struct Chip: View {
    @Environment(\.palette) private var theme
    let title: String
    var symbol = ""
    var platform: Service?
    var active: Bool
    var dense = false
    let action: () -> Void
    @LocalState private var over = false
    init(
        _ title: String, symbol: String = "", platform: Service? = nil, active: Bool, dense: Bool = false,
        action: @escaping () -> Void
    ) {
        self.title = title
        self.symbol = symbol
        self.platform = platform
        self.active = active
        self.dense = dense
        self.action = action
    }
    var body: some View {
        Button(action: action) {
            HStack(spacing: 5) {
                if let platform { ServiceDot(service: platform) }
                if !symbol.isEmpty { Image(systemName: symbol).font(.system(size: 12, weight: .medium)) }
                Text(title).lineLimit(1)
            }
            .font(.system(size: 13, weight: active ? .semibold : .medium))
            .foregroundStyle(active ? theme.accentText : over ? Color.primary : theme.secondary)
            .padding(.horizontal, dense ? 6 : platform == nil ? 14 : 11).frame(height: 32)
            .background(active ? theme.selected : over ? theme.inset : theme.inset.opacity(0.65), in: Capsule())
        }
        .buttonStyle(TapStyle()).fixedSize().onHover { over = $0 }
        .accessibilityAddTraits(active ? .isSelected : [])
    }
}
struct ServicesBar: View {
    let selected: Service?
    var first: String? = "精选"
    var symbol = "sparkles"
    let change: (Service?) -> Void
    var body: some View {
        ViewThatFits(in: .horizontal) {
            chips(dense: false, showDots: true)
            chips(dense: true, showDots: true)
            chips(dense: true, showDots: false)
            Menu(selected?.title ?? first ?? "选择平台") {
                if let first { Button(first) { change(nil) } }
                ForEach(Service.allCases) { item in Button(item.title) { change(item) } }
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }
    private func chips(dense: Bool, showDots: Bool) -> some View {
        HStack(spacing: dense ? 4 : 8) {
            if let first {
                Chip(first, symbol: dense ? "" : symbol, active: selected == nil, dense: dense) { change(nil) }
            }
            ForEach(Service.allCases) { item in
                Chip(item.short, platform: showDots ? item : nil, active: selected == item, dense: dense) {
                    change(item)
                }
            }
        }
        .fixedSize()
    }
}
struct Placeholder: View {
    let symbol: String
    let title: String
    var detail = ""
    var label = ""
    var action: (() -> Void)?
    @Environment(\.palette) private var theme
    var body: some View {
        VStack(spacing: 14) {
            Image(systemName: symbol).font(.system(size: 36, weight: .light)).foregroundStyle(theme.accent)
                .frame(width: 74, height: 74).background(theme.selected.opacity(0.7), in: Circle())
            Text(title).font(.title3.bold())
            if !detail.isEmpty {
                Text(detail).multilineTextAlignment(.center).foregroundStyle(.secondary).lineSpacing(3)
            }
            if let action { Button(label, action: action).controlSize(.large).buttonStyle(.borderedProminent) }
        }
        .padding(18).frame(maxWidth: .infinity, maxHeight: .infinity)
    }
}
struct SearchBar: View {
    @Environment(Store.self) private var store
    @Environment(\.palette) private var theme
    var body: some View {
        Button(action: store.search) {
            HStack(spacing: 10) {
                Image(systemName: "magnifyingglass").font(.system(size: 15, weight: .medium))
                Text("搜索主播、房间号或链接").lineLimit(1)
                Spacer()
                Text("⌘ K").font(.system(size: 11, weight: .medium)).padding(.horizontal, 6).padding(.vertical, 3)
                    .background(theme.surface, in: RoundedRectangle(cornerRadius: 5))
            }
            .padding(.horizontal, 14).frame(height: 38).foregroundStyle(theme.secondary)
            .background(theme.inset, in: Capsule())
        }
        .buttonStyle(TapStyle()).frame(maxWidth: 400)
    }
}
struct Header<Actions: View>: View {
    let title: String
    var back: (() -> Void)?
    var mark = false
    @ViewBuilder var actions: () -> Actions
    var body: some View {
        HStack(spacing: 10) {
            if let back { Glyph("chevron.backward", "返回", action: back) }
            if mark { BrandMark(size: 32) }
            Text(title).font(.system(size: 23, weight: .bold)).lineLimit(1).layoutPriority(1)
            Spacer(minLength: 6)
            actions()
        }
        .frame(height: 44)
    }
}
struct BrandMark: View {
    var size: CGFloat = 34
    private static let icon = Bundle.main.url(forResource: "PureStream", withExtension: "icns")
        .flatMap(NSImage.init(contentsOf:))
    var body: some View {
        Group {
            if let icon = Self.icon {
                Image(nsImage: icon).resizable().scaledToFit().scaleEffect(1.16)
            } else {
                ZStack {
                    RoundedRectangle(cornerRadius: size * 0.26).fill(Color(rgb: 0x14203e))
                    Image(systemName: "play.circle").font(.system(size: size * 0.67, weight: .medium))
                        .foregroundStyle(.cyan)
                }
            }
        }
        .frame(width: size, height: size).accessibilityHidden(true)
    }
}
struct SectionHeading: View {
    let title: String
    @Environment(\.palette) private var theme
    var body: some View {
        HStack {
            Text(title).font(.system(size: 15, weight: .semibold)).foregroundStyle(theme.accent); Spacer()
        }
    }
}
struct Toast: View {
    let value: String
    var body: some View {
        if !value.isEmpty {
            Text(value).foregroundStyle(.white).font(.callout.weight(.medium))
                .padding(.vertical, 11).padding(.horizontal, 20).background(.black.opacity(0.84), in: Capsule())
                .frame(maxWidth: 560).padding(.bottom, 20).allowsHitTesting(false)
        }
    }
}
