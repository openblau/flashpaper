// SoundtrackView.swift

import AVFoundation
import UIKit
import UniformTypeIdentifiers

/// The preview player stays on the camera. Only the immutable clip goes to the encoder.
final class SoundtrackSelection {
    let file: ImportedAudioFile
    let player: AVAudioPlayer
    let duration: TimeInterval
    var start: TimeInterval = 0

    init(pickerCopy: URL) async throws {
        file = ImportedAudioFile(pickerCopy: pickerCopy)
        let asset = AVURLAsset(url: pickerCopy)
        guard try await asset.load(.isExportable), try await !asset.load(.hasProtectedContent),
              try await asset.loadTracks(withMediaType: .video).isEmpty,
              try await !asset.loadTracks(withMediaType: .audio).isEmpty else {
            throw OutgoingMovie.ValidationError.missingAudio
        }
        let player = try AVAudioPlayer(contentsOf: pickerCopy)
        guard let duration = MediaDuration.valid(player.duration) else {
            throw OutgoingMovie.ValidationError.missingAudio
        }
        self.player = player
        self.duration = duration
    }

    var clip: MusicClip {
        MusicClip(file: file, start: start)
    }
}

extension CameraViewController: UIDocumentPickerDelegate {
    func chooseAudioFile() {
        guard presentedViewController == nil else { return }
        Current.editingSubject.send(.none)
        let picker = UIDocumentPickerViewController(forOpeningContentTypes: [.audio], asCopy: true)
        picker.delegate = self
        present(picker, animated: true)
    }

    private func returnToMusic(after picker: UIDocumentPickerViewController) {
        let reopen = { [weak self] in
            guard self?.viewIfLoaded?.window != nil else { return }
            Current.editingSubject.send(.music)
        }
        if picker.transitionCoordinator?.animate(alongsideTransition: nil, completion: { _ in reopen() }) != true {
            reopen()
        }
    }

    func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) {
        returnToMusic(after: controller)
    }

    func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
        guard let url = urls.first, url.isFileURL else { return }
        Task { [weak self] in
            do {
                let selection = try await SoundtrackSelection(pickerCopy: url)
                guard let self else { return }
                MusicProvider.clearAttachment()
                previewView.cameraOverlay.soundtrack = selection
                returnToMusic(after: controller)
            } catch {
                self?.returnToMusic(after: controller)
                self?.showSendError("Choose a playable, unprotected audio file.")
            }
        }
    }
}

final class SoundtrackView: MusicCardPanel, AVAudioPlayerDelegate {
    private let selection: SoundtrackSelection
    var onRemove: (() -> Void)?

    init(keyboardHeight: CGFloat, selection: SoundtrackSelection) {
        self.selection = selection
        super.init(keyboardHeight: keyboardHeight, provider: .automatic)
        heading.text = "Audio in next video"
        options.isHidden = true
        toggle.accessibilityLabel = "Include audio file"
        toggle.accessibilityHint = "Turn off to remove this file."
        toggle.addAction(UIAction { [weak self] _ in self?.onRemove?() }, for: .valueChanged)
        setSync(true, animated: false)
        title.text = selection.file.url.deletingPathExtension().lastPathComponent
        artist.text = "Mix with microphone"
        labels.accessibilityLabel = [title.text, artist.text].compactMap { $0 }.joined(separator: ", ")
        cover.image = UIImage(systemName: "waveform", withConfiguration: UIImage.SymbolConfiguration(pointSize: 36))
        cover.contentMode = .center
        let length = selection.duration
        duration.text = MediaDuration.label(length, rounded: .down)
        scrubber.maximumValue = Float(max(0, length - 0.001))
        scrubber.accessibilityLabel = "Audio start time"
        scrubber.addAction(UIAction { [weak self] _ in
            guard let self else { return }
            cue(scrubberPosition)
        }, for: .valueChanged)
        rewind.addAction(UIAction { [weak self] _ in
            guard let self else { return }
            cue(selection.start - 5)
        }, for: .touchUpInside)
        playPause.addAction(UIAction { [weak self] _ in self?.togglePreview() }, for: .touchUpInside)
        selection.player.delegate = self
        cue(selection.start)
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    private func cue(_ time: TimeInterval) {
        selection.player.stop()
        setPlaying(false)
        selection.start = max(0, min(time, selection.duration - 0.001))
        scrubber.value = Float(selection.start)
        elapsed.text = MediaDuration.label(selection.start, rounded: .down) ?? "0:00"
        scrubber.accessibilityValue = elapsed.text
    }

    private func togglePreview() {
        let player = selection.player
        if player.isPlaying {
            player.pause()
        } else {
            player.currentTime = selection.start
            player.play()
        }
        setPlaying(player.isPlaying)
    }

    override func didMoveToWindow() {
        super.didMoveToWindow()
        if window == nil { selection.player.stop() }
    }

    nonisolated func audioPlayerDidFinishPlaying(_ player: AVAudioPlayer, successfully flag: Bool) {
        Task { @MainActor [weak self] in self?.setPlaying(false) }
    }
}
