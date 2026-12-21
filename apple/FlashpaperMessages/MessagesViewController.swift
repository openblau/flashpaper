// MessagesViewController.swift
// Copyright (c) 2026 Flashpaper, LLC

import Messages
import UIKit
#if FLASH_TEST_HOST
@testable import Flashpaper
#endif

class MessagesViewController: MSMessagesAppViewController {
    private let camera = FlashCamera()
    private let busy = UIActivityIndicatorView(style: .large)
    private var thread: FlashThread?
    private var expandCameraOnActivation = false
    private var viewer: FlashViewer?
    private var operation: Task<Void, Never>?
    private var requestID = UUID()
    private var selectedID: UUID?
    var draftRegistry: FlashDraftRegistry = .shared

    override func viewDidLoad() {
        super.viewDidLoad()
        draftRegistry.sweep()
        view.backgroundColor = .black
        camera.frame = view.bounds
        camera.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        view.addSubview(camera)
        camera.onToggleSize = { [weak self] in
            guard let self else { return }
            requestPresentationStyle(presentationStyle == .expanded ? .compact : .expanded)
        }
        camera.onCapture = { [weak self] media in self?.insertCapture(media) }
        camera.onError = { [weak self] message in self?.report(message) }
        busy.hidesWhenStopped = true
        busy.color = .white
        busy.backgroundColor = .black.withAlphaComponent(0.5)
        busy.frame = view.bounds
        busy.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        view.addSubview(busy)
    }

    override func willBecomeActive(with conversation: MSConversation) {
        super.willBecomeActive(with: conversation)
        loadViewIfNeeded()
        camera.setExpanded(presentationStyle == .expanded)
        let next = FlashThread(conversation)
        if next != thread {
            clearDraft()
            thread = next
            expandCameraOnActivation = presentationStyle != .transcript
        }
        if let selected = conversation.selectedMessage, !selected.isPending {
            open(selected)
        }
    }

    override func didTransition(to presentationStyle: MSMessagesAppPresentationStyle) {
        super.didTransition(to: presentationStyle)
        camera.setExpanded(presentationStyle == .expanded)
    }

    override func didBecomeActive(with conversation: MSConversation) {
        super.didBecomeActive(with: conversation)
        guard presentationStyle != .transcript else { return }
        if let window = view.window { Haptics.install(in: window) }
        guard viewer == nil, operation == nil, presentedViewController == nil else { return }
        expandCameraIfNeeded()
        camera.start()
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        // Messages can initially report the previous height while reopening the drawer.
        expandCameraIfNeeded()
        expandCameraOnActivation = false
    }

    private func expandCameraIfNeeded() {
        guard expandCameraOnActivation, presentationStyle == .compact,
              viewer == nil, operation == nil, presentedViewController == nil else { return }
        expandCameraOnActivation = false
        requestPresentationStyle(.expanded)
    }

    override func willResignActive(with conversation: MSConversation) {
        super.willResignActive(with: conversation)
        camera.stop()
        viewer?.pause()
    }

    override func didResignActive(with conversation: MSConversation) {
        super.didResignActive(with: conversation)
        clearDraft()
        thread = nil
    }

    private func clearDraft() {
        expandCameraOnActivation = false
        camera.editor.reset()
        requestID = UUID()
        selectedID = nil
        operation?.cancel()
        operation = nil
        busy.stopAnimating()
        camera.stop()
        viewer?.pause()
        viewer?.removeFromSuperview()
        viewer = nil
    }

    private func newFlash() {
        clearDraft()
        if thread != nil { camera.start() }
    }

    /// Insert into the current draft. Only the Messages send arrow delivers it.
    private func insertCapture(_ media: FlashMedia) {
        guard let thread, operation == nil, viewer == nil, selectedID == nil else { return }
        let id = requestID
        camera.isUserInteractionEnabled = false
        busy.startAnimating()
        // The shutter returns to photo mode before AVFoundation finishes writing a movie.
        let watermark = switch media {
        case .photo: camera.editor.watermark
        case .video: camera.editor.videoWatermark
        }
        operation = Task { [weak self] in
            guard let self, self.requestID == id, !Task.isCancelled else { return }
            let messageID = UUID()
            let registry = self.draftRegistry
            do {
                let prepared = try await media.applying(watermark, draftRoot: registry.root)
                guard self.requestID == id, !Task.isCancelled else { return }
                guard let conversation = self.activeConversation, FlashThread(conversation) == thread else {
                    self.newFlash()
                    self.report("The conversation changed. Create a new flash here.")
                    return
                }
                try await conversation.insert(FlashMessage.make(prepared, id: messageID))
                // Commit ownership immediately upon insert succeeding — even if a concurrent
                // clearDraft() mutated requestID while awaiting insert — so FlashFiles.deinit
                // never deletes an already-inserted draft (F109).
                if case let .video(files) = prepared {
                    files.commit(for: messageID, registry: registry)
                }
                guard self.requestID == id else { return }
                self.clearDraft()
                Haptics.play(.success)
                self.dismiss()
            } catch {
                guard self.requestID == id else { return }
                self.operation = nil
                self.busy.stopAnimating()
                self.camera.stop()
                Haptics.play(.error)
                let alert = UIAlertController(title: "Couldn’t add this flash", message: nil, preferredStyle: .alert)
                alert.addAction(UIAlertAction(title: "Try Again", style: .default) { [weak self] _ in
                    guard let self, self.requestID == id else { return }
                    self.insertCapture(media)
                })
                alert.addAction(UIAlertAction(title: "Discard", style: .cancel) { [weak self] _ in
                    guard let self, self.requestID == id else { return }
                    self.newFlash()
                })
                self.presentError(alert)
            }
        }
    }

    override func didStartSending(_ message: MSMessage, conversation: MSConversation) {
        super.didStartSending(message, conversation: conversation)
        // Keep the local movie readable for a bounded upload grace window while Messages uploads it (F109).
        if let id = FlashMessage.identifier(message) {
            draftRegistry.markSending(messageID: id)
        }
    }

    override func didCancelSending(_ message: MSMessage, conversation: MSConversation) {
        super.didCancelSending(message, conversation: conversation)
        if let id = FlashMessage.identifier(message) {
            draftRegistry.cancel(messageID: id)
        }
    }

    override func didSelect(_ message: MSMessage, conversation: MSConversation) {
        super.didSelect(message, conversation: conversation)
        guard thread == FlashThread(conversation), !message.isPending else { return }
        open(message)
    }

    private func open(_ message: MSMessage) {
        guard let key = FlashMessage.identifier(message), selectedID != key else { return }
        clearDraft()
        selectedID = key
        let layout = message.layout as? MSMessageTemplateLayout
        if let image = layout?.image {
            showReceived(FlashViewer(image: image))
        } else if let file = layout?.mediaFileURL, file.isFileURL {
            busy.startAnimating()
            operation = Task { [weak self] in
                let movie = await FlashViewer.video(at: file)
                guard let self, self.selectedID == key, !Task.isCancelled else { return }
                if let movie { self.showReceived(movie) }
                else { self.replyInConversation() }
            }
        } else {
            replyInConversation()
        }
    }

    private func showReceived(_ panel: FlashViewer) {
        busy.stopAnimating()
        operation = nil
        panel.frame = view.bounds
        panel.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        panel.onClose = { [weak self] in self?.dismiss() }
        panel.onReply = { [weak self] in self?.newFlash() }
        viewer = panel
        view.insertSubview(panel, belowSubview: busy)
        if presentationStyle == .compact { requestPresentationStyle(.expanded) }
    }

    private func replyInConversation() {
        // Messages can keep a transcript preview after the underlying media
        // becomes unavailable. Still allow a new, independent reply.
        newFlash()
        report("Open the original in the conversation. You can create a new flash here.")
    }

    private func presentError(_ alert: UIAlertController) {
        guard viewIfLoaded?.window != nil, presentedViewController == nil, !isBeingDismissed else { return }
        present(alert, animated: true)
    }

    private func report(_ message: String) {
        guard viewIfLoaded?.window != nil, presentedViewController == nil, !isBeingDismissed else { return }
        Haptics.play(.error)
        let alert = UIAlertController(title: "Flashpaper", message: message, preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: "OK", style: .default))
        presentError(alert)
    }
}
