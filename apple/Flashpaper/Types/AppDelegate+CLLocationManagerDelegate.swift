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
            Current.currentLocationSubject.send(currentLocation)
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
            if let cityWithContext = item.addressRepresentations?.cityWithContext, !cityWithContext.isEmpty {
                Current.currentAddressSubject.send(cityWithContext)
            } else if let fullAddress = item.addressRepresentations?.fullAddress(includingRegion: false, singleLine: true),
                      !fullAddress.isEmpty {
                Current.currentAddressSubject.send(fullAddress)
            }
        } catch {
            AppLogger.coreLocation.error("Reverse geocoding failed: \(error.localizedDescription, privacy: .public)")
        }
    }
}
