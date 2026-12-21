// AppDelegate+CLLocationManagerDelegate.swift
// Copyright (c) 2020 Flashpaper, LLC

import CoreLocation
import MapKit
import os

extension AppDelegate: CLLocationManagerDelegate {
    private static let reverseGeocodeTimeout: Duration = .seconds(5)

    nonisolated func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) {
        let status = manager.authorizationStatus
        Task { @MainActor in
            Current.currentLocationAuthorizationSubject.send(status)
            if status == .authorizedWhenInUse || status == .authorizedAlways {
                Current.locationManager.startMonitoringSignificantLocationChanges()
                Current.locationManager.requestLocation()
            } else if status == .denied || status == .restricted {
                self.cancelReverseGeocode()
                self.locationSnapshots.clear()
                Current.currentLocationSubject.send(nil)
                Current.currentAddressSubject.send(nil)
                Current.currentLocationSnapshotSubject.send(nil)
            }
        }
    }

    nonisolated func locationManager(_: CLLocationManager, didUpdateLocations locations: [CLLocation]) {
        guard let currentLocation = locations.last else { return }
        Task { @MainActor in
            guard let snapshot = self.locationSnapshots.accept(currentLocation) else { return }
            Current.currentLocationSubject.send(snapshot.location)
            Current.currentAddressSubject.send(snapshot.address)
            Current.currentLocationSnapshotSubject.send(snapshot)
            self.startReverseGeocode(for: currentLocation)
        }
    }

    nonisolated func locationManager(_: CLLocationManager, didFailWithError error: Error) {
        AppLogger.coreLocation.error("Location update failed: \(error.localizedDescription, privacy: .public)")
    }

    private func cancelReverseGeocode() {
        reverseGeocodeTask?.cancel()
        reverseGeocodeTask = nil
        activeGeocodeRequest?.cancel()
        activeGeocodeRequest = nil
    }

    private func startReverseGeocode(for location: CLLocation) {
        cancelReverseGeocode()
        guard let request = MKReverseGeocodingRequest(location: location) else { return }
        activeGeocodeRequest = request
        reverseGeocodeTask = Task { [weak self] in
            let timeout = Task {
                try? await Task.sleep(for: Self.reverseGeocodeTimeout)
                if !Task.isCancelled { request.cancel() }
            }
            defer {
                timeout.cancel()
                if self?.activeGeocodeRequest === request {
                    self?.activeGeocodeRequest = nil
                }
            }
            do {
                let mapItems = try await request.mapItems
                guard !Task.isCancelled, let self else { return }
                let status = Current.locationManager.authorizationStatus
                guard status == .authorizedWhenInUse || status == .authorizedAlways else { return }
                guard let item = mapItems.first else { return }
                let address = item.addressRepresentations?.cityWithContext
                let city = address?.isEmpty == false ? address : nil
                guard let snapshot = self.locationSnapshots.complete(location, address: city) else { return }
                Current.currentAddressSubject.send(snapshot.address)
                Current.currentLocationSnapshotSubject.send(snapshot)
            } catch {
                guard !Task.isCancelled else { return }
                AppLogger.coreLocation.error("Reverse geocoding failed: \(error.localizedDescription, privacy: .public)")
            }
        }
    }
}
