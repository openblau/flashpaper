// PlaybackViewController+MKMapViewDelegate.swift
// Copyright (c) 2020 Flashpaper, LLC

import MapKit

extension PlaybackViewController: MKMapViewDelegate {
    func mapViewDidFinishLoadingMap(_ mapView: MKMapView) {
        reloadOverlays(mapView: mapView)
    }

    func mapView(_: MKMapView, rendererFor overlay: MKOverlay) -> MKOverlayRenderer {
        guard let polyline = overlay as? MKPolyline else {
            return MKOverlayRenderer()
        }

        let renderer = MKPolylineRenderer(polyline: polyline)
        renderer.lineWidth = 3.0
        renderer.strokeColor = .systemYellow
        return renderer
    }

    func mapView(_ mapView: MKMapView, viewFor annotation: MKAnnotation) -> MKAnnotationView? {
        guard let sender = annotation as? MKPointAnnotation else { return nil }

        if let photo = senderImage, photo.size.width > 0, photo.size.height > 0 {
            let pin = mapView.dequeueReusableAnnotationView(withIdentifier: SenderPhotoPin.id) as? SenderPhotoPin
                ?? SenderPhotoPin(annotation: sender, reuseIdentifier: SenderPhotoPin.id)
            pin.configure(sender: sender, photo: photo)
            return pin
        }

        let marker = (mapView.dequeueReusableAnnotationView(withIdentifier: MKMarkerAnnotationView.id) as? MKMarkerAnnotationView)
            ?? MKMarkerAnnotationView(annotation: annotation, reuseIdentifier: MKMarkerAnnotationView.id)
        marker.annotation = annotation
        marker.animatesWhenAdded = true
        marker.markerTintColor = .systemYellow
        return marker
    }

    func mapView(_ mapView: MKMapView, didUpdate _: MKUserLocation) {
        reloadOverlays(mapView: mapView)
    }

    private func reloadOverlays(mapView: MKMapView) {
        mapView.removeOverlays(mapView.overlays)

        guard let theirCoordinate = mapView.annotations
            .first(where: { !($0 is MKUserLocation) })?
            .coordinate,
            let myCoordinate = mapView.userLocation.location?.coordinate else {
            return
        }

        var coordinates = [theirCoordinate, myCoordinate]
        let geodesicPolyline = MKGeodesicPolyline(coordinates: &coordinates, count: coordinates.count)
        mapView.addOverlay(geodesicPolyline)
    }
}

/// Keep the full-color portrait above the coordinate so the tip points to the sender.
final class SenderPhotoPin: MKAnnotationView {
    static let id = "SenderPhotoPin"

    func configure(sender: MKPointAnnotation, photo: UIImage) {
        annotation = sender
        displayPriority = .required
        isAccessibilityElement = true
        accessibilityLabel = sender.title.flatMap { $0.isEmpty || $0 == "-" ? nil : $0 } ?? "Sender"
        let size = CGSize(width: 48, height: 54)
        centerOffset = CGPoint(x: 0, y: -size.height / 2)
        image = UIGraphicsImageRenderer(size: size).image { _ in
            let circle = CGRect(origin: .zero, size: CGSize(width: size.width, height: size.width))
            UIColor.white.setFill()
            UIBezierPath(ovalIn: circle).fill()
            let pointer = UIBezierPath()
            pointer.move(to: CGPoint(x: 15, y: 45))
            pointer.addLine(to: CGPoint(x: 23, y: 53))
            pointer.addQuadCurve(to: CGPoint(x: 25, y: 53), controlPoint: CGPoint(x: 24, y: 54))
            pointer.addLine(to: CGPoint(x: 33, y: 45))
            pointer.close()
            pointer.fill()

            let crop = circle.insetBy(dx: 3, dy: 3)
            UIBezierPath(ovalIn: crop).addClip()
            let scale = max(crop.width / photo.size.width, crop.height / photo.size.height)
            let width = photo.size.width * scale
            let height = photo.size.height * scale
            photo.draw(in: CGRect(x: crop.midX - width / 2, y: crop.midY - height / 2, width: width, height: height))
        }
        layer.shadowColor = UIColor.black.cgColor
        layer.shadowOpacity = 0.28
        layer.shadowRadius = 3
        layer.shadowOffset = CGSize(width: 0, height: 2)
    }
}
