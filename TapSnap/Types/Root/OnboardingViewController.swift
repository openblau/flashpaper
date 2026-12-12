// OnboardingViewController.swift
// Copyright (c) 2020 Tapsnap, LLC

import UIKit

final class OnboardingViewController: UIViewController {
    private let valueAction: @MainActor (OnboardingViewController) -> Void
    private let secondaryAction: (@MainActor (OnboardingViewController) -> Void)?
    private var primaryButtonTitle: String
    private let step: OnboardingStep
    private let photos: OnboardingPhotoStack
    private let headline = UILabel()
    private let valueDescription = UILabel()
    private var hasAppeared = false

    let valueError = UILabel()
    let valueButton = UIButton(configuration: .filled())
    let secondaryButton = UIButton(configuration: .plain())

    init(step: OnboardingStep = .iCloud,
         title: String,
         image: UIImage?,
         description: String,
         buttonText: String,
         secondaryButtonText: String? = nil,
         valueAction: @escaping @MainActor (OnboardingViewController) -> Void,
         secondaryAction: (@MainActor (OnboardingViewController) -> Void)? = nil) {
        self.step = step
        photos = OnboardingPhotoStack(step: step, symbol: image)
        self.valueAction = valueAction
        self.secondaryAction = secondaryAction
        primaryButtonTitle = buttonText
        super.init(nibName: nil, bundle: nil)

        self.title = title.replacingOccurrences(of: "\n", with: " ")
        let heading = NSMutableAttributedString(string: title)
        if let accent = title.range(of: "\n") {
            heading.addAttribute(.foregroundColor, value: OnboardingStyle.mint,
                                 range: NSRange(accent.upperBound..., in: title))
        }
        headline.attributedText = heading
        headline.accessibilityLabel = self.title
        valueDescription.text = description
        valueError.isHidden = true
        valueButton.configuration?.title = buttonText
        secondaryButton.configuration?.title = secondaryButtonText
        secondaryButton.isHidden = secondaryButtonText == nil || secondaryAction == nil
        navigationItem.hidesBackButton = true
    }

    required init?(coder _: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = OnboardingStyle.background
        bootstrap()
    }

    override func viewIsAppearing(_ animated: Bool) {
        super.viewIsAppearing(animated)
        guard !hasAppeared else { return }
        hasAppeared = true
        guard !UIAccessibility.isReduceMotionEnabled else { return }
        view.layoutIfNeeded()
        photos.animateIn(first: step == .iCloud)
        for (index, label) in [headline, valueDescription].enumerated() {
            label.alpha = 0
            label.transform = CGAffineTransform(translationX: 0, y: 8)
            UIView.animate(springDuration: 0.3, delay: Double(index + 2) * 0.05, options: .allowUserInteraction) {
                label.alpha = 1
                label.transform = .identity
            }
        }
    }

    func show(error: String? = nil) {
        let message = error?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        valueError.text = message
        valueError.isHidden = message.isEmpty
        if !message.isEmpty, viewIfLoaded?.window != nil {
            Haptics.play(.warning)
            UIAccessibility.post(notification: .announcement, argument: message)
        }
    }

    func setButtonTitle(_ title: String) {
        primaryButtonTitle = title
        if valueButton.isEnabled {
            valueButton.configuration?.title = title
        }
    }

    func setLoading(_ isLoading: Bool) {
        var config = valueButton.configuration ?? .filled()
        config.showsActivityIndicator = isLoading
        config.title = isLoading ? nil : primaryButtonTitle
        config.image = isLoading ? nil : UIImage(systemName: "arrow.forward")
        valueButton.configuration = config
        valueButton.accessibilityLabel = isLoading ? primaryButtonTitle : nil
        valueButton.isEnabled = !isLoading
        secondaryButton.isEnabled = !isLoading
    }

    private func header() -> UIStackView {
        let mark = UIImageView(image: UIImage(resource: .tapMark))
        mark.tintColor = OnboardingStyle.mint
        mark.contentMode = .scaleAspectFit
        mark.widthAnchor.constraint(equalToConstant: 33).isActive = true
        mark.heightAnchor.constraint(equalToConstant: 28).isActive = true
        let name = UILabel()
        name.text = "TapSnap"
        name.font = Self.roundedFont(size: 23)
        name.textColor = .white

        let progress = UIStackView()
        progress.isAccessibilityElement = true
        progress.accessibilityLabel = L10n.onboardingProgress(step.rawValue + 1, OnboardingStep.allCases.count)
        progress.spacing = 5
        progress.distribution = .fillEqually
        for item in OnboardingStep.allCases {
            let segment = UIView()
            segment.layer.cornerRadius = 2.5
            let reached = item.rawValue <= step.rawValue
            segment.backgroundColor = reached ? OnboardingStyle.mint : UIColor(white: 0.22, alpha: 1)
            progress.addArrangedSubview(segment)
        }
        progress.widthAnchor.constraint(equalToConstant: 110).isActive = true
        progress.heightAnchor.constraint(equalToConstant: 5).isActive = true

        let header = UIStackView(arrangedSubviews: [mark, name, UIView(), progress])
        header.alignment = .center
        header.spacing = 8
        return header
    }

    private static func roundedFont(size: CGFloat) -> UIFont {
        let font = UIFont.systemFont(ofSize: size, weight: .heavy)
        return UIFont(descriptor: font.fontDescriptor.withDesign(.rounded) ?? font.fontDescriptor, size: size)
    }

    private func configureLabels() {
        for label in [headline, valueDescription, valueError] {
            label.numberOfLines = 0
            label.adjustsFontForContentSizeCategory = true
            label.textAlignment = .center
            label.setContentCompressionResistancePriority(.required, for: .vertical)
        }
        headline.font = UIFontMetrics(forTextStyle: .largeTitle).scaledFont(for: Self.roundedFont(size: 42),
                                                                           compatibleWith: traitCollection)
        headline.accessibilityTraits.insert(.header)
        valueDescription.font = .preferredFont(forTextStyle: .body, compatibleWith: traitCollection)
        valueDescription.textColor = OnboardingStyle.secondary
        valueDescription.lineBreakStrategy = .pushOut
        valueError.font = .preferredFont(forTextStyle: .footnote, compatibleWith: traitCollection)
        valueError.textColor = .systemRed
    }

    private func configureButtons() {
        var config = valueButton.configuration ?? .filled()
        let mint = OnboardingStyle.mint
        config.baseBackgroundColor = mint
        config.background.backgroundColorTransformer = UIConfigurationColorTransformer { _ in mint }
        config.activityIndicatorColorTransformer = UIConfigurationColorTransformer { _ in .black }
        config.baseForegroundColor = OnboardingStyle.background
        config.cornerStyle = .capsule
        config.contentInsets = .init(top: 16, leading: 20, bottom: 16, trailing: 20)
        config.image = UIImage(systemName: "arrow.forward")
        config.imagePlacement = .trailing
        config.imagePadding = 10
        config.titleAlignment = .center
        config.titleLineBreakMode = .byWordWrapping
        config.titleTextAttributesTransformer = UIConfigurationTextAttributesTransformer { incoming in
            var attributes = incoming
            attributes.font = UIFont.preferredFont(forTextStyle: .headline)
            return attributes
        }
        valueButton.configuration = config
        valueButton.addAction(UIAction { [weak self] _ in
            guard let self else { return }
            Haptics.play(.tap)
            self.valueAction(self)
        }, for: .touchUpInside)
        valueButton.configurationUpdateHandler = { button in
            let pressed = button.isHighlighted && !UIAccessibility.isReduceMotionEnabled
            UIView.animate(springDuration: 0.16, options: [.allowUserInteraction, .beginFromCurrentState]) {
                button.transform = pressed ? CGAffineTransform(scaleX: 0.97, y: 0.97) : .identity
            }
        }

        secondaryButton.configuration?.baseForegroundColor = OnboardingStyle.secondary
        secondaryButton.addAction(UIAction { [weak self] _ in
            guard let self else { return }
            Haptics.play(.tap)
            self.secondaryAction?(self)
        }, for: .touchUpInside)
        for button in [valueButton, secondaryButton] {
            button.setContentCompressionResistancePriority(.required, for: .vertical)
        }
    }
}

extension OnboardingViewController: ViewBootstrappable {
    func configureViews() {
        configureLabels()
        configureButtons()
        let scroll = UIScrollView()
        scroll.contentInsetAdjustmentBehavior = .never
        scroll.delaysContentTouches = false
        scroll.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(scroll)

        // Reserve the same space for "Not Now" so the primary action stays under the thumb.
        let secondarySlot = UIStackView(arrangedSubviews: [secondaryButton])
        secondarySlot.heightAnchor.constraint(greaterThanOrEqualToConstant: 48).isActive = true
        let body = UIStackView(arrangedSubviews: [valueDescription])
        body.axis = .vertical
        body.alignment = .center
        valueDescription.widthAnchor.constraint(lessThanOrEqualToConstant: 316).isActive = true

        let topSpace = UIView()
        let bottomSpace = UIView()
        let stack = UIStackView(arrangedSubviews: [
            header(), topSpace, photos, headline, body, valueError, bottomSpace, valueButton, secondarySlot,
        ])
        stack.axis = .vertical
        stack.setCustomSpacing(34, after: photos)
        stack.setCustomSpacing(14, after: headline)
        stack.setCustomSpacing(12, after: body)
        stack.setCustomSpacing(6, after: valueButton)
        stack.translatesAutoresizingMaskIntoConstraints = false
        scroll.addSubview(stack)

        NSLayoutConstraint.activate([
            topSpace.heightAnchor.constraint(equalTo: bottomSpace.heightAnchor),
            topSpace.heightAnchor.constraint(greaterThanOrEqualToConstant: 20),
            valueButton.heightAnchor.constraint(greaterThanOrEqualToConstant: 60),
        ])
        constrain(stack, in: scroll)
    }

    private func constrain(_ stack: UIStackView, in scroll: UIScrollView) {
        let safe = view.safeAreaLayoutGuide
        let content = scroll.contentLayoutGuide
        let frame = scroll.frameLayoutGuide
        let width = stack.widthAnchor.constraint(equalTo: frame.widthAnchor, constant: -48)
        width.priority = .defaultHigh
        let fit = content.heightAnchor.constraint(equalTo: frame.heightAnchor)
        fit.priority = .defaultHigh
        let photoHeight = photos.heightAnchor.constraint(equalTo: stack.widthAnchor, multiplier: 0.86)
        photoHeight.priority = UILayoutPriority(740)

        NSLayoutConstraint.activate([
            scroll.topAnchor.constraint(equalTo: safe.topAnchor),
            scroll.bottomAnchor.constraint(equalTo: safe.bottomAnchor),
            scroll.leadingAnchor.constraint(equalTo: safe.leadingAnchor),
            scroll.trailingAnchor.constraint(equalTo: safe.trailingAnchor),
            content.widthAnchor.constraint(equalTo: frame.widthAnchor),
            content.heightAnchor.constraint(greaterThanOrEqualTo: frame.heightAnchor),
            fit, width, photoHeight,
            stack.topAnchor.constraint(equalTo: content.topAnchor, constant: 16),
            stack.bottomAnchor.constraint(equalTo: content.bottomAnchor, constant: -8),
            stack.centerXAnchor.constraint(equalTo: content.centerXAnchor),
            stack.widthAnchor.constraint(lessThanOrEqualToConstant: 480),
            stack.widthAnchor.constraint(lessThanOrEqualTo: frame.widthAnchor, constant: -48),
            photos.heightAnchor.constraint(greaterThanOrEqualToConstant: 164),
        ])
    }
}

final class OnboardingTransition: NSObject, UIViewControllerAnimatedTransitioning {
    func transitionDuration(using _: UIViewControllerContextTransitioning?) -> TimeInterval {
        UIAccessibility.isReduceMotionEnabled ? 0.2 : 0.125
    }

    func animateTransition(using context: UIViewControllerContextTransitioning) {
        guard let next = context.viewController(forKey: .to), let page = context.view(forKey: .to) else {
            context.completeTransition(false)
            return
        }
        page.frame = context.finalFrame(for: next)
        page.alpha = 0
        context.containerView.addSubview(page)
        UIView.animate(withDuration: transitionDuration(using: context), delay: 0, options: .allowUserInteraction) {
            page.alpha = 1
        } completion: { _ in
            context.completeTransition(!context.transitionWasCancelled)
        }
    }
}
