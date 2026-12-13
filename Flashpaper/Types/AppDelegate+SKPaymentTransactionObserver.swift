// AppDelegate+SKPaymentTransactionObserver.swift
// Copyright (c) 2020 Flashpaper, LLC

import os
import StoreKit

extension AppDelegate {
    func startStoreKitTransactionListener() -> Task<Void, Never> {
        Task {
            for await verificationResult in Transaction.updates {
                switch verificationResult {
                case let .verified(transaction):
                    await transaction.finish()
                    AppLogger.storeKit.info("Finished verified transaction for product \(transaction.productID, privacy: .public)")
                case let .unverified(_, verificationError):
                    AppLogger.storeKit.error("Unverified StoreKit transaction: \(verificationError.localizedDescription, privacy: .public)")
                }
            }
        }
    }
}
