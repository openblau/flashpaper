// PhoneGroupsView.swift

import AuthenticationServices
import CloudKit
import Combine
import SwiftUI

enum GroupMemberSelection {
    case owned(CKRecord.ID)
    case received(PhoneMembership)

    func memberships(in rows: [PhoneMembership]) -> [PhoneMembership] {
        switch self {
        case let .owned(recordID):
            guard let id = UUID(uuidString: recordID.recordName) else { return [] }
            return rows.filter { $0.owned && $0.group == id && $0.state != .closed }
        case let .received(selected):
            // A fresh invitation from the same phone must be opened separately.
            return rows.filter {
                !$0.owned && $0.id == selected.id && $0.generation == selected.generation && $0.state != .closed
            }
        }
    }

    func inviteCandidates(phones: [Data], memberships: [PhoneMembership]) -> [Data] {
        guard case .owned = self else { return [] }
        let existing = Set(self.memberships(in: memberships).map(\.peer))
        return phones.filter { !existing.contains($0) }
    }
}

private struct PairPhones: UIViewControllerRepresentable {
    let group: CKRecord

    func makeUIViewController(context: Context) -> UINavigationController {
        UINavigationController(rootViewController: ProximityPairingViewController(initialGroup: group))
    }

    func updateUIViewController(_ controller: UINavigationController, context: Context) {}
}

private struct PhoneInviteSheet: Identifiable, UIViewControllerRepresentable {
    let url: URL
    var id: URL { url }

    func makeUIViewController(context: Context) -> UIActivityViewController {
        UIActivityViewController(activityItems: [url], applicationActivities: nil)
    }

    func updateUIViewController(_ controller: UIActivityViewController, context: Context) {}
}

/// One row per single-use link, so each person can be sent a different one.
private struct InviteLinksView: View {
    struct Batch: Identifiable {
        let id = UUID()
        let group: String
        let links: [URL]
        var message: String {
            "Join my Flashpaper group “\(group)”. Each link works for one person, so take one nobody else has used:\n\n"
                + links.enumerated().map { "\($0.offset + 1). \($0.element.absoluteString)" }.joined(separator: "\n\n")
        }
    }

    let batch: Batch
    @Environment(\.dismiss) private var dismiss
    @State private var shared = Set<URL>()
    @State private var sharing: PhoneInviteSheet?

    var body: some View {
        NavigationStack {
            List {
                Section {
                    ForEach(Array(batch.links.enumerated()), id: \.element) { index, link in
                        Button {
                            shared.insert(link)
                            sharing = PhoneInviteSheet(url: link)
                        } label: {
                            Label("Link \(index + 1)", systemImage: shared.contains(link) ? "checkmark.circle.fill" : "square.and.arrow.up")
                        }
                    }
                } footer: {
                    Text("Send a different link to each person. Every link works once and expires in 24 hours. A checkmark shows the links you’ve opened.")
                }
                Section {
                    ShareLink(item: batch.message) { Label("Share All in One Message", systemImage: "list.number") }
                } footer: {
                    Text("Useful for a group chat. Each person takes one link.")
                }
            }
            .sheet(item: $sharing) { $0 }
            .navigationTitle("\(batch.links.count) Invite Links")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } } }
        }
    }
}

private struct InvitePhonesView: View {
    let phones: [(peer: Data, name: String)]
    let invite: ([Data]) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var chosen = Set<Data>()

    var body: some View {
        NavigationStack {
            List {
                Button(chosen.count == phones.count ? "Deselect All" : "Select All") {
                    chosen = chosen.count == phones.count ? [] : Set(phones.map(\.peer))
                }
                ForEach(phones, id: \.peer) { phone in
                    Button {
                        if chosen.remove(phone.peer) == nil { chosen.insert(phone.peer) }
                    } label: {
                        HStack {
                            Text(phone.name).foregroundStyle(.primary)
                            Spacer()
                            Image(systemName: chosen.contains(phone.peer) ? "checkmark.circle.fill" : "circle")
                        }
                    }
                    .accessibilityAddTraits(chosen.contains(phone.peer) ? .isSelected : [])
                }
            }
            .navigationTitle("Invite Paired Phones")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button(chosen.isEmpty ? "Invite" : "Invite \(chosen.count)") {
                        dismiss()
                        invite(phones.map(\.peer).filter(chosen.contains))
                    }
                    .disabled(chosen.isEmpty)
                }
            }
        }
    }
}

struct PhoneGroupsView: View {
    let selection: GroupMemberSelection
    let openSharing: (CKRecord) async -> Void

    @Environment(\.dismiss) private var dismiss
    @State private var contacts = PeerPush.Contacts()
    @State private var portraits = [PhoneMembership.ID: GroupMemberGrid.Portrait]()
    @State private var rows = [PhoneMembership]()
    @State private var roster: PhoneRoster?
    @State private var group: CKRecord?
    @State private var awaitingSnapshot = true
    @State private var cloudMembers = [GroupMemberGrid.Portrait]()
    @State private var cloudRevision = 0
    @State private var loadingCloud = false
    @State private var cloudFailed = false
    @State private var pairing = false
    @State private var inviteSheet: PhoneInviteSheet?
    @State private var linkBatch: InviteLinksView.Batch?
    @State private var choosingPhones = false
    @State private var busy = false
    @State private var status = ""
    @State private var ending: PhoneMembership?
    @State private var confirmingDeleteGroup = false
    @State private var deleteConfirmationText = ""
    private let push = PeerPush.shared

    private var title: String {
        if let group { return GroupInvitation.name(of: group) }
        if case let .received(row) = selection { return row.title }
        return "Members"
    }

    private func reload() {
        contacts = push.contacts()
        rows = selection.memberships(in: push.memberships())
        roster = rows.first.flatMap { push.roster(for: $0) }
        portraits = Dictionary(uniqueKeysWithValues: rows.map { row in
            let person = push.profile(for: row)?.portrait
            return (row.id, GroupMemberGrid.Portrait(name: push.customLabel(row.peer) ?? person?.name, photo: person?.photo))
        })
    }

    var body: some View {
        NavigationStack {
            List {
                if busy { ProgressView() }
                if !status.isEmpty { Text(status).font(.callout).foregroundStyle(.secondary) }
                switch selection {
                case .owned:
                    if let group {
                        ownerSections(group)
                    } else if awaitingSnapshot {
                        ProgressView("Loading members…")
                    } else {
                        unavailable
                    }
                case .received:
                    if let row = rows.first {
                        receivedSections(row)
                    } else if !busy {
                        unavailable
                    }
                }
            }
            .disabled(busy)
            .navigationTitle(title)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() }.disabled(busy) } }
            .interactiveDismissDisabled(busy)
            .sheet(isPresented: $pairing, onDismiss: reload) {
                if let group { PairPhones(group: group) }
            }
            .sheet(item: $inviteSheet) { $0 }
            .sheet(item: $linkBatch) { InviteLinksView(batch: $0) }
            .sheet(isPresented: $choosingPhones) {
                if let group, let id = UUID(uuidString: group.recordID.recordName) {
                    InvitePhonesView(phones: selection.inviteCandidates(phones: contacts.phones, memberships: rows).map {
                        ($0, contacts.names[$0] ?? "Phone")
                    }) { invite($0, to: id) }
                }
            }
            .confirmationDialog(confirmationTitle, isPresented: Binding(get: { ending != nil }, set: {
                if !$0 { ending = nil }
            }), titleVisibility: .visible, presenting: ending) { row in
                Button(endLabel(row), role: .destructive) { end(row) }
            }
            .alert(L10n.titleDeleteGroup, isPresented: $confirmingDeleteGroup) {
                TextField(DeleteGroupAlertFactory.confirmationText, text: $deleteConfirmationText)
                    .textInputAutocapitalization(.characters)
                    .autocorrectionDisabled()
                Button(L10n.titleCancel, role: .cancel) {
                    deleteConfirmationText = ""
                    Haptics.play(.cancel)
                }
                Button(L10n.titleDelete, role: .destructive) {
                    guard let group, deleteConfirmationText == DeleteGroupAlertFactory.confirmationText else { return }
                    deleteConfirmationText = ""
                    deleteOwnedGroup(group)
                }
                .disabled(deleteConfirmationText != DeleteGroupAlertFactory.confirmationText)
            } message: {
                Text(DeleteGroupAlertFactory.confirmationMessage(for: title))
            }
            .onAppear {
                reload()
                push.refresh()
            }
            .onReceive(push.groupChanges) { reload() }
            .task {
                guard case let .owned(id) = selection else {
                    if case let .received(row) = selection { await PhoneMedia.shared.requestRoster(row) }
                    return
                }
                for await groups in Current.cloudKitGroupsSubject.values {
                    guard !Task.isCancelled else { return }
                    guard let groups else {
                        awaitingSnapshot = true
                        continue
                    }
                    group = GroupInvitation.ownedGroups(groups, restrictedTo: id).first
                    awaitingSnapshot = false
                    if group == nil {
                        pairing = false
                        inviteSheet = nil
                        linkBatch = nil
                        choosingPhones = false
                        ending = nil
                        confirmingDeleteGroup = false
                        deleteConfirmationText = ""
                        cloudMembers = []
                    }
                    cloudRevision += 1
                }
            }
            .task(id: cloudRevision) {
                guard let group else { return }
                loadingCloud = true
                let people = await GroupMemberGrid.portraits(for: group, limit: .max)
                guard !Task.isCancelled else { return }
                if let people { cloudMembers = people }
                cloudFailed = people == nil
                loadingCloud = false
            }
        }
    }

    private var unavailable: some View {
        ContentUnavailableView("Group Unavailable", systemImage: "person.2.slash",
                               description: Text("Return to My Groups to see your current memberships."))
    }

    @ViewBuilder private func ownerSections(_ group: CKRecord) -> some View {
        let members = rows.filter { $0.state == .member }
        let pending = rows.filter { $0.state == .invited }
        Section("Members") {
            LabeledContent("You", value: "Owner")
            ForEach(cloudMembers.indices, id: \.self) { index in
                let person = cloudMembers[index]
                LabeledContent {
                    Text("iCloud")
                } label: {
                    memberLabel(person.name ?? "Member", photo: person.photo)
                }
            }
            if loadingCloud { ProgressView("Loading iCloud members…") }
            else if cloudFailed { Button("Retry Loading iCloud Members") { cloudRevision += 1 } }
            ForEach(members) { row in
                HStack {
                    phoneLabel(row)
                    Spacer()
                    options(row)
                }
            }
        }

        Section {
            Button { run("") { await openSharing(group) } } label: {
                Label(group.share == nil ? "Share via iCloud" : "Manage iCloud Members", systemImage: "person.icloud")
            }
        } header: {
            Text("iCloud (iPhone to iPhone)")
        } footer: {
            Text("iPhone members pull photos and videos directly from your iCloud share. No Google account is needed.")
        }

        if let id = UUID(uuidString: group.recordID.recordName) {
            if !pending.isEmpty {
                Section("Pending Invitations") {
                    ForEach(pending) { row in
                        HStack {
                            Text(phoneName(row))
                            Spacer()
                            Button("Resend") { invite(row.peer, to: id) }.buttonStyle(.bordered)
                            options(row)
                        }
                    }
                }
            }

            Section {
                let candidates = selection.inviteCandidates(phones: contacts.phones, memberships: rows)
                if !candidates.isEmpty {
                    Button { choosingPhones = true } label: {
                        Label("Invite Paired Phones", systemImage: "person.badge.plus")
                    }
                }
                Button {
                    run("", failure: "Couldn’t create a link. Check your connection and notification settings, then try again.") {
                        inviteSheet = PhoneInviteSheet(url: try await push.createLink(for: group))
                    }
                } label: {
                    Label("Invite Link", systemImage: "link.badge.plus")
                }
                Menu {
                    ForEach([2, 3, 5, 10, PeerPush.maximumBatchLinks], id: \.self) { count in
                        Button("\(count) people") { createLinks(count, for: group) }
                    }
                } label: {
                    Label("Invite Several People", systemImage: "person.3")
                }
                Button { pairing = true } label: {
                    Label("Share Nearby", systemImage: "iphone.gen3.radiowaves.left.and.right")
                }
                if let active = members.first {
                    Button { tap(active) } label: {
                        Label("Send Group Tap", systemImage: "hand.tap")
                    }
                }
            } header: {
                Text("Android & Cross-Platform")
            } footer: {
                Text("Each link works once on iPhone or Android and expires in 24 hours. Invite Several People creates a separate link for each person. Cross-platform flashes are encrypted before upload to iCloud or Google Drive. " + PeerStorage.disclosure)
            }

        }

        Section {
            Button(role: .destructive) {
                Haptics.play(.tap)
                deleteConfirmationText = ""
                confirmingDeleteGroup = true
            } label: {
                Label(L10n.titleDeleteGroup, systemImage: "trash")
            }
        } footer: {
            Text("Deleting this group permanently removes everybody from it.")
        }
    }

    @ViewBuilder private func receivedSections(_ row: PhoneMembership) -> some View {
        Section(row.state == .member ? "Members" : "Invitation") {
            LabeledContent { Text("Owner") } label: { phoneLabel(row) }
            if row.state == .member {
                LabeledContent("You", value: "Member")
                if let roster {
                    ForEach(Array(roster.people.enumerated()), id: \.offset) { index, person in
                        if index > 0 {
                            LabeledContent { Text("Member") } label: {
                                memberLabel(person.name ?? "Member", photo: person.portrait.photo)
                            }
                        }
                    }
                }
            } else if row.state == .joining {
                HStack(spacing: 10) {
                    ProgressView()
                    Text("Connecting — waiting for confirmation")
                }
                .foregroundStyle(.secondary)
            }
        }
        Section {
            if row.state == .member {
                Button("Send Group Tap") { tap(row) }
            } else {
                Button(row.state == .joining ? "Retry" : "Join Group") {
                    run("", failure: "Still connecting — keep Flashpaper open on both phones and retry.") {
                        try await push.joinGroup(row)
                    }
                }
            }
            Button(endLabel(row), role: .destructive) { ending = row }
        } footer: {
            Text(PeerStorage.disclosure)
        }
    }

    private func phoneName(_ row: PhoneMembership) -> String {
        portraits[row.id]?.name ?? contacts.names[row.peer] ?? "Paired phone"
    }

    private func phoneLabel(_ row: PhoneMembership) -> some View {
        memberLabel(phoneName(row), photo: portraits[row.id]?.photo)
    }

    private func memberLabel(_ name: String, photo: UIImage?) -> some View {
        HStack(spacing: 12) {
            if let photo {
                Image(uiImage: photo).resizable().scaledToFill().frame(width: 32, height: 32).clipShape(Circle())
            } else {
                Image(systemName: "person.crop.circle").font(.title2).frame(width: 32, height: 32)
            }
            Text(name)
        }
    }

    private func options(_ row: PhoneMembership) -> some View {
        Menu {
            Button(endLabel(row), role: .destructive) { ending = row }
        } label: {
            Image(systemName: "ellipsis.circle").frame(width: 44, height: 44)
        }.accessibilityLabel("Options for \(phoneName(row))").buttonStyle(.borderless)
    }

    private var confirmationTitle: String {
        guard let row = ending else { return "" }
        if !row.owned { return row.state == .member ? "Leave \(title)?" : "Decline the invitation to \(title)?" }
        return row.state == .member ? "Remove \(phoneName(row)) from \(title)?" : "Cancel \(phoneName(row))’s invitation to \(title)?"
    }

    private func endLabel(_ row: PhoneMembership) -> String {
        if row.owned { return row.state == .member ? "Remove Member" : "Cancel Invitation" }
        return row.state == .member ? "Leave Group" : "Decline Invitation"
    }

    private func end(_ row: PhoneMembership) {
        guard rows.contains(row) else { return }
        run("", failure: "Couldn’t confirm the change on the other phone. Check My Groups for the latest status.") {
            try await push.endMembership(row)
            if !row.owned { dismiss() }
        }
    }

    private func deleteOwnedGroup(_ group: CKRecord) {
        guard !busy else { return }
        busy = true
        status = ""
        Haptics.play(.tap)
        Task {
            let deleted = await CKContainer.flashpaper.removeGroup(recordID: group.recordID)
            Haptics.confirm(deleted)
            if deleted {
                dismiss()
            } else {
                status = "Couldn’t delete this group. Check your connection and try again."
                busy = false
                reload()
            }
        }
    }

    private func invite(_ peer: Data, to id: UUID) {
        run("Invitation sent.") { try await push.invitePhone(to: id, peer: peer) }
    }

    private func invite(_ peers: [Data], to id: UUID) {
        guard !busy else { return }
        busy = true
        status = ""
        Task {
            let failed = await push.invitePhones(to: id, peers: peers)
            let sent = peers.count - failed.count
            if failed.isEmpty {
                status = sent == 1 ? "Invitation sent." : "\(sent) invitations sent."
            } else {
                let names = failed.map { contacts.names[$0] ?? "Phone" }.formatted()
                status = "Sent \(sent) of \(peers.count). Couldn’t reach \(names). Try again."
            }
            Haptics.confirm(failed.isEmpty)
            busy = false
            reload()
        }
    }

    private func createLinks(_ count: Int, for group: CKRecord) {
        run("", failure: "Couldn’t create the links. Check your connection and notification settings, then try again.") {
            let links = try await push.createLinks(for: group, count: count)
            linkBatch = .init(group: GroupInvitation.name(of: group), links: links)
        }
    }

    private func tap(_ row: PhoneMembership) {
        run("Group tap sent.") { try await push.tapGroup(row) }
    }

    private func run(_ success: String, failure: String = "Couldn’t reach every phone. Open Flashpaper on both phones and retry.",
                     action: @escaping () async throws -> Void) {
        guard !busy else { return }
        busy = true
        status = ""
        Task {
            do {
                try await action()
                status = success
            } catch { status = failure }
            busy = false
            reload()
        }
    }
}
