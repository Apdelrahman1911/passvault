import AppIntents
import SwiftUI
import WidgetKit

private struct Entry: TimelineEntry {
    let date: Date
}

private struct Provider: TimelineProvider {
    func placeholder(in context: Context) -> Entry { Entry(date: .now) }
    func getSnapshot(in context: Context, completion: @escaping (Entry) -> Void) {
        completion(Entry(date: .now))
    }
    func getTimeline(in context: Context, completion: @escaping (Timeline<Entry>) -> Void) {
        completion(Timeline(entries: [Entry(date: .now)], policy: .never))
    }
}

@main
struct PassVaultWidget: Widget {
    var body: some WidgetConfiguration {
        StaticConfiguration(kind: "PassVaultQuick", provider: Provider()) { _ in
            VStack(alignment: .leading) {
                Text("PassVault").font(.headline)
                Button(intent: SearchIntent()) { Label("Open Search", systemImage: "magnifyingglass") }
                Button(intent: GeneratorIntent()) { Label("Open Generator", systemImage: "key") }
                Button(intent: LockIntent()) { Label("Lock Vault", systemImage: "lock") }
            }
            .privacySensitive()
            .containerBackground(.fill.tertiary, for: .widget)
        }
        .configurationDisplayName("PassVault")
        .description("Open a vault tool or lock PassVault.")
        .supportedFamilies([.systemMedium])
    }
}
