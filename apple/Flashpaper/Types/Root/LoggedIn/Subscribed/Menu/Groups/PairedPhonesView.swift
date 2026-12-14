// PairedPhonesView.swift

import SwiftUI

struct PairedPhonesView: View {
    @Environment(\.dismiss) private var dismiss
    @State private var contacts = PeerPush.shared.contacts()
    @State private var selection = Set<Data>()
    @State private var sending = false
    @State private var status = ""
    @State private var editingName = false
    @State private var renamePhone: Data?
    @State private var removePhone: Data?
    @State private var name = ""

    private var trimmed: String { name.trimmingCharacters(in: .whitespacesAndNewlines) }

    var body: some View {
        NavigationStack {
            Group {
                if contacts.phones.isEmpty {
                    ContentUnavailableView("No Paired Phones", systemImage: "iphone.radiowaves.left.and.right",
                        description: Text("Open Tap to Pair. Choose Share Group on one phone and Join Group on the other."))
                } else {
                    List {
                        if !contacts.lists.isEmpty {
                            Section("Saved lists") {
                                ForEach(contacts.lists.keys.sorted(), id: \.self) { list in
                                    Button {
                                        selection = Set(contacts.lists[list] ?? [])
                                        status = ""
                                    } label: {
                                        HStack {
                                            Label(list, systemImage: "person.2")
                                            Spacer()
                                            Text("\(contacts.lists[list]?.count ?? 0)").foregroundStyle(.secondary)
                                        }
                                    }
                                    .swipeActions {
                                        Button("Delete", role: .destructive) {
                                            PeerPush.shared.saveList(list, selection: [])
                                            contacts = PeerPush.shared.contacts()
                                        }
                                    }
                                }
                            }
                        }
                        Section {
                            ForEach(contacts.phones, id: \.self) { peer in
                                HStack {
                                    Button {
                                        if !selection.insert(peer).inserted { selection.remove(peer) }
                                        status = ""
                                    } label: {
                                        Label(contacts.names[peer] ?? "Phone",
                                              systemImage: selection.contains(peer) ? "checkmark.circle.fill" : "circle")
                                            .frame(maxWidth: .infinity, alignment: .leading)
                                            .contentShape(Rectangle())
                                    }
                                    .buttonStyle(.borderless)
                                    Menu {
                                        Button("Rename") {
                                            renamePhone = peer
                                            name = contacts.names[peer] ?? ""
                                            editingName = true
                                        }
                                        Button("Unpair", role: .destructive) { removePhone = peer }
                                    } label: {
                                        Image(systemName: "ellipsis.circle").accessibilityLabel("Phone options")
                                    }
                                }
                            }
                        } header: { Text("Choose recipients") } footer: {
                            Text("Send a private notification to each selected phone. Lists stay on this iPhone. No photos or videos are shared.")
                        }
                        Section {
                            Button("Save Selection as List") {
                                name = ""
                                renamePhone = nil
                                editingName = true
                            }
                            .disabled(selection.isEmpty)
                            Button("Send a Tap (\(selection.count))", action: send)
                                .disabled(selection.isEmpty)
                            if sending { ProgressView() }
                            if !status.isEmpty { Text(status).foregroundStyle(.secondary) }
                        }
                    }
                    .disabled(sending)
                }
            }
            .navigationTitle("Paired Phones")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { Button("Done") { dismiss() }.disabled(sending) }
            .interactiveDismissDisabled(sending)
            .alert(renamePhone == nil ? "Save List" : "Rename Phone", isPresented: $editingName) {
                TextField("Name", text: $name)
                Button("Cancel", role: .cancel) {}
                Button("Save") {
                    if let renamePhone { PeerPush.shared.rename(renamePhone, to: trimmed) }
                    else { PeerPush.shared.saveList(trimmed, selection: selection) }
                    contacts = PeerPush.shared.contacts()
                }
                .disabled(trimmed.isEmpty || trimmed.count > 48 || (renamePhone == nil && contacts.lists[trimmed] != nil))
            }
            .alert("Unpair this phone?", isPresented: Binding(get: { removePhone != nil }, set: { if !$0 { removePhone = nil } })) {
                Button("Cancel", role: .cancel) {}
                Button("Unpair", role: .destructive) {
                    guard let peer = removePhone else { return }
                    selection.remove(peer)
                    PeerPush.shared.unpair(peer)
                    contacts = PeerPush.shared.contacts()
                }
            } message: {
                Text("To exchange taps again, you’ll need to pair again.")
            }
        }
    }

    private func send() {
        guard !sending, !selection.isEmpty else { return }
        sending = true
        status = ""
        let recipients = selection
        Task {
            for peer in recipients {
                do {
                    try await PeerPush.shared.send(PeerNotice(), to: peer)
                    selection.remove(peer)
                } catch { continue }
            }
            status = selection.isEmpty ? "Tap sent." : "\(selection.count) couldn’t be reached. Only those phones remain selected."
            sending = false
        }
    }
}
