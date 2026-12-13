// OnboardingViewController.swift
// Copyright (c) 2020 Tapsnap, LLC

import UIKit

final class OnboardingViewController: UIViewController {
    private let valueAction: @MainActor (OnboardingViewController) -> Void
    private let secondaryAction: (@MainActor (OnboardingViewController) -> Void)?
    private var primaryButtonTitle: String
    private let step: OnboardingStep
    private let photos: OnboardingPhotoStack
    private let light = CAGradientLayer()
    private let headline = UILabel()
    private let valueDescription = UILabel()
    private var hasAppeared = false

    let progress = UIPageControl()
    let valueError = UILabel()
    let valueButton = UIButton(configuration: .prominentGlass())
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
        headline.text = title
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
        view.backgroundColor = .systemBackground
        light.type = .radial
        light.startPoint = CGPoint(x: 0.5, y: 0.5)
        light.endPoint = CGPoint(x: 1, y: 1)
        view.layer.insertSublayer(light, at: 0)
        bootstrap()
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        let center = photos.convert(CGPoint(x: photos.bounds.midX, y: photos.bounds.midY), to: view)
        let radius = min(photos.bounds.width, photos.bounds.height * 1.08)
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        light.frame = CGRect(x: center.x - radius, y: center.y - radius, width: radius * 2, height: radius * 2)
        let color = step.light.resolvedColor(with: traitCollection)
        light.colors = [color.withAlphaComponent(0.24).cgColor, color.withAlphaComponent(0).cgColor]
        CATransaction.commit()
    }

    override func viewIsAppearing(_ animated: Bool) {
        super.viewIsAppearing(animated)
        guard !hasAppeared else { return }
        hasAppeared = true
        if let scene = view.window?.windowScene {
            overrideUserInterfaceStyle = scene.traitCollection.userInterfaceStyle
            scene.registerForTraitChanges([UITraitUserInterfaceStyle.self]) { [weak self] (scene: UIWindowScene, _) in
                self?.overrideUserInterfaceStyle = scene.traitCollection.userInterfaceStyle
            }
        }
        if step == .iCloud, !UIAccessibility.isReduceMotionEnabled {
            animateEntry(from: nil)
        }
    }

    fileprivate func animateEntry(from previous: OnboardingViewController?,
                                  completion: @escaping () -> Void = {}) {
        view.layoutIfNeeded()
        photos.animateIn(from: previous?.step, completion: completion)
        if let previous {
            // Only one set of photos is visible during a push. Blend the ambient color separately.
            let tint = CABasicAnimation(keyPath: "colors")
            tint.fromValue = previous.light.colors
            tint.toValue = light.colors
            tint.duration = 0.42
            light.add(tint, forKey: "lighting")
            progress.currentPage = previous.step.rawValue
            UIView.animate(withDuration: 0.3) { self.progress.currentPage = self.step.rawValue }
        }
        for (index, label) in [headline, valueDescription].enumerated() {
            label.alpha = 0
            label.transform = CGAffineTransform(translationX: 0, y: 8)
            UIView.animate(springDuration: 0.38, delay: Double(index + 1) * 0.05, options: .allowUserInteraction) {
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
        var config = valueButton.configuration ?? .prominentGlass()
        config.showsActivityIndicator = isLoading
        config.title = isLoading ? nil : primaryButtonTitle
        valueButton.configuration = config
        valueButton.accessibilityLabel = isLoading ? primaryButtonTitle : nil
        valueButton.isEnabled = !isLoading
        secondaryButton.isEnabled = !isLoading
    }

    private func header() -> UIView {
        let mark = UIImageView(image: UIImage(resource: .tapMark))
        mark.tintColor = .label
        mark.contentMode = .scaleAspectFit
        mark.widthAnchor.constraint(equalToConstant: 26).isActive = true
        mark.heightAnchor.constraint(equalToConstant: 22).isActive = true
        let name = UILabel()
        name.text = "TapSnap"
        name.font = .systemFont(ofSize: 20, weight: .semibold)
        let brand = UIStackView(arrangedSubviews: [mark, name])
        brand.alignment = .center
        brand.spacing = 6
        let header = UIStackView(arrangedSubviews: [brand])
        header.axis = .vertical
        header.alignment = .center
        return header
    }

    private func configureProgress() {
        progress.numberOfPages = OnboardingStep.allCases.count
        progress.currentPage = step.rawValue
        progress.currentPageIndicatorTintColor = .label
        progress.pageIndicatorTintColor = .tertiaryLabel
        progress.isUserInteractionEnabled = false
        progress.isAccessibilityElement = true
        progress.accessibilityTraits = .staticText
        progress.accessibilityLabel = L10n.onboardingProgress(step.rawValue + 1, OnboardingStep.allCases.count)
        progress.accessibilityValue = ""
    }

    private func configureLabels() {
        for label in [headline, valueDescription, valueError] {
            label.numberOfLines = 0
            label.adjustsFontForContentSizeCategory = true
            label.textAlignment = .center
            label.setContentCompressionResistancePriority(.required, for: .vertical)
        }
        headline.font = UIFontMetrics(forTextStyle: .largeTitle).scaledFont(for: .systemFont(ofSize: 36, weight: .bold),
                                                                           compatibleWith: traitCollection)
        headline.accessibilityTraits.insert(.header)
        valueDescription.font = .preferredFont(forTextStyle: .body, compatibleWith: traitCollection)
        valueDescription.textColor = UIColor.label.withAlphaComponent(0.68)
        valueDescription.lineBreakStrategy = .pushOut
        valueError.font = .preferredFont(forTextStyle: .footnote, compatibleWith: traitCollection)
        valueError.textColor = .systemRed
    }

    private func configureButtons() {
        var config = valueButton.configuration ?? .prominentGlass()
        config.buttonSize = .large
        config.cornerStyle = .capsule
        config.contentInsets = .init(top: 15, leading: 20, bottom: 15, trailing: 20)
        config.activityIndicatorColorTransformer = UIConfigurationColorTransformer { _ in .white }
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

        secondaryButton.configuration?.buttonSize = .medium
        secondaryButton.configuration?.titleLineBreakMode = .byWordWrapping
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
        configureProgress()
        configureLabels()
        configureButtons()
        let scroll = UIScrollView()
        scroll.contentInsetAdjustmentBehavior = .never
        scroll.delaysContentTouches = false
        scroll.showsVerticalScrollIndicator = false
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
            header(), topSpace, photos, headline, body, valueError, bottomSpace, progress, valueButton, secondarySlot
        ])
        stack.axis = .vertical
        stack.setCustomSpacing(22, after: photos)
        stack.setCustomSpacing(14, after: headline)
        stack.setCustomSpacing(8, after: body)
        stack.setCustomSpacing(12, after: progress)
        stack.setCustomSpacing(6, after: valueButton)
        stack.translatesAutoresizingMaskIntoConstraints = false
        scroll.addSubview(stack)

        NSLayoutConstraint.activate([
            topSpace.heightAnchor.constraint(equalTo: bottomSpace.heightAnchor),
            topSpace.heightAnchor.constraint(greaterThanOrEqualToConstant: 16),
            valueButton.heightAnchor.constraint(greaterThanOrEqualToConstant: 56)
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
        let photoHeight = photos.heightAnchor.constraint(equalTo: stack.widthAnchor, multiplier: 0.84)
        photoHeight.priority = UILayoutPriority(740)

        NSLayoutConstraint.activate([
            scroll.topAnchor.constraint(equalTo: safe.topAnchor),
            scroll.bottomAnchor.constraint(equalTo: safe.bottomAnchor),
            scroll.leadingAnchor.constraint(equalTo: safe.leadingAnchor),
            scroll.trailingAnchor.constraint(equalTo: safe.trailingAnchor),
            content.widthAnchor.constraint(equalTo: frame.widthAnchor),
            content.heightAnchor.constraint(greaterThanOrEqualTo: frame.heightAnchor),
            fit, width, photoHeight,
            stack.topAnchor.constraint(equalTo: content.topAnchor, constant: 12),
            stack.bottomAnchor.constraint(equalTo: content.bottomAnchor, constant: -8),
            stack.centerXAnchor.constraint(equalTo: content.centerXAnchor),
            stack.widthAnchor.constraint(lessThanOrEqualToConstant: 480),
            stack.widthAnchor.constraint(lessThanOrEqualTo: frame.widthAnchor, constant: -48),
            photos.heightAnchor.constraint(greaterThanOrEqualToConstant: 164)
        ])
    }
}

final class OnboardingTransition: NSObject, UIViewControllerAnimatedTransitioning {
    func transitionDuration(using _: UIViewControllerContextTransitioning?) -> TimeInterval {
        UIAccessibility.isReduceMotionEnabled ? 0.2 : OnboardingPhotoStack.transitionDuration
    }

    func animateTransition(using context: UIViewControllerContextTransitioning) {
        guard let next = context.viewController(forKey: .to), let page = context.view(forKey: .to) else {
            context.completeTransition(false)
            return
        }
        page.frame = context.finalFrame(for: next)
        if !UIAccessibility.isReduceMotionEnabled,
           let previous = context.viewController(forKey: .from) as? OnboardingViewController,
           let incoming = next as? OnboardingViewController {
            context.containerView.addSubview(page)
            incoming.animateEntry(from: previous) {
                context.completeTransition(!context.transitionWasCancelled)
            }
        } else {
            page.alpha = 0
            context.containerView.addSubview(page)
            UIView.animate(withDuration: transitionDuration(using: context)) {
                page.alpha = 1
            } completion: { _ in
                context.completeTransition(!context.transitionWasCancelled)
            }
        }
    }
}
