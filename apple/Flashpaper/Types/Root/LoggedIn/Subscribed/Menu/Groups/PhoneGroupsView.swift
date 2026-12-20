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
    @State private var busy = false
    @State private var status = ""
    @State private var ending: PhoneMembership?
    @State private var confirmingDeleteGroup = false
    @State private var deleteConfirmationText = ""
    @State private var driveEmail = GoogleDriveClient.shared.connectedEmail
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
                driveEmail = GoogleDriveClient.shared.connectedEmail
                reload()
                push.refresh()
            }
            .onReceive(push.groupChanges) { reload() }
            .onReceive(GoogleDriveClient.shared.connectionChanged) {
                driveEmail = GoogleDriveClient.shared.connectedEmail
            }
            .task {
                guard case let .owned(id) = selection else {
                    if case let .received(row) = selection { await PhoneMedia.shared.requestRoster(row) }
                    return
                }
                for await groups in Current.cloudKitGroupsSubject.values {
                    guard !Task.isCancelled else { return }
                    group = GroupInvitation.ownedGroups(groups ?? [], restrictedTo: id).first
                    awaitingSnapshot = false
                    if group == nil {
                        pairing = false
                        inviteSheet = nil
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
                    Menu {
                        ForEach(candidates, id: \.self) { peer in
                            Button(contacts.names[peer] ?? "Phone") { invite(peer, to: id) }
                        }
                    } label: {
                        Label("Invite a Paired Phone", systemImage: "person.badge.plus")
                    }
                }
                Button {
                    run("", failure: "Couldn’t create a link. Check your connection and notification settings, then try again.") {
                        inviteSheet = PhoneInviteSheet(url: try await push.createLink(for: group))
                    }
                } label: {
                    Label("Invite Link", systemImage: "link.badge.plus")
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
                Text("Each link works once on iPhone or Android and expires in 24 hours. Create a separate link for each person. Cross-platform flashes are stored encrypted in the sender’s Google Drive and pulled directly by members.")
            }

            googleDriveSection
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

    @ViewBuilder private var googleDriveSection: some View {
        Section {
            if let driveEmail {
                LabeledContent {
                    Text(driveEmail).foregroundStyle(.secondary)
                } label: {
                    Label("Connected", systemImage: "checkmark.circle.fill")
                        .foregroundStyle(.green, .primary)
                }
            } else {
                Button { connectGoogleDrive() } label: {
                    Label("Connect Google Drive", systemImage: "externaldrive.badge.plus")
                }
            }
        } header: {
            Text("Google Drive (Android Sharing)")
        } footer: {
            Text(driveEmail == nil
                 ? "Connect your Google Drive to send or pull encrypted photos and videos with Android members. Media never passes through Flashpaper servers."
                 : "Encrypted cross-platform flashes are stored in your Google Drive until members pull them. Manage or disconnect in Menu → Cloud Storage.")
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
        }
        googleDriveSection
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

    private func tap(_ row: PhoneMembership) {
        run("Group tap sent.") { try await push.tapGroup(row) }
    }

    private func connectGoogleDrive() {
        guard !busy else { return }
        let window = UIApplication.shared.connectedScenes
            .compactMap { $0 as? UIWindowScene }
            .flatMap(\.windows)
            .first(where: \.isKeyWindow)
        guard let window else {
            status = "Couldn’t open Google sign-in right now."
            return
        }
        busy = true
        status = ""
        Task {
            do {
                try await GoogleDriveClient.shared.connect(from: window)
                driveEmail = GoogleDriveClient.shared.connectedEmail
                status = "Google Drive connected."
            } catch let error as ASWebAuthenticationSessionError where error.code == .canceledLogin {
                status = ""
            } catch {
                status = error.localizedDescription
            }
            busy = false
            reload()
        }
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
