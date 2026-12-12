// PlaybackViewController+MKMapViewDelegate.swift
// Copyright (c) 2020 Tapsnap, LLC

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
        guard !(annotation is MKUserLocation) else { return nil }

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
