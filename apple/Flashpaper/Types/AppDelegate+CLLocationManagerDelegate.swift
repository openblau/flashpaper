// AppDelegate+CLLocationManagerDelegate.swift
// Copyright (c) 2020 Flashpaper, LLC

import CoreLocation
import MapKit
import os

extension AppDelegate: CLLocationManagerDelegate {
    nonisolated func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) {
        let status = manager.authorizationStatus
        Task { @MainActor in
            Current.currentLocationAuthorizationSubject.send(status)
            if status == .authorizedWhenInUse || status == .authorizedAlways {
                Current.locationManager.startMonitoringSignificantLocationChanges()
                Current.locationManager.requestLocation()
            }
        }
    }

    nonisolated func locationManager(_: CLLocationManager, didUpdateLocations locations: [CLLocation]) {
        guard let currentLocation = locations.last else { return }
        Task { @MainActor in
            let snapshot = self.locationSnapshots.update(currentLocation)
            Current.currentLocationSubject.send(snapshot.location)
            Current.currentAddressSubject.send(snapshot.address)
            Current.currentLocationSnapshotSubject.send(snapshot)
            await self.reverseGeocode(location: currentLocation)
        }
    }

    nonisolated func locationManager(_: CLLocationManager, didFailWithError error: Error) {
        AppLogger.coreLocation.error("Location update failed: \(error.localizedDescription, privacy: .public)")
    }

    private func reverseGeocode(location: CLLocation) async {
        guard let request = MKReverseGeocodingRequest(location: location) else { return }
        do {
            let mapItems = try await request.mapItems
            guard let item = mapItems.first else { return }
            let address = item.addressRepresentations?.cityWithContext
            let city = address?.isEmpty == false ? address : nil
            guard let snapshot = self.locationSnapshots.complete(location, address: city) else { return }
            Current.currentAddressSubject.send(snapshot.address)
            Current.currentLocationSnapshotSubject.send(snapshot)
        } catch {
            AppLogger.coreLocation.error("Reverse geocoding failed: \(error.localizedDescription, privacy: .public)")
        }
    }
}
