// swift-tools-version: 5.9
// Prebuilt iOS dependencies for Flashpaper.
// Firebase: 13.3.0
// Nearby: a972054ce945496b8c549a2143f43ebaa6561325
// Refresh via .github/workflows/ios-deps.yml or ./apple/scripts/build-ios-deps.sh --sync-package <tag>.

import PackageDescription

let package = Package(
  name: "FlashpaperDeps",
  platforms: [
    .iOS(.v15),
  ],
  products: [
    .library(
      name: "NearbyConnections",
      targets: ["NearbyConnections"]
    ),
    .library(
      name: "FirebaseMessaging",
      targets: ["FirebaseMessagingDeps"]
    ),
    .library(
      name: "FirebaseAppCheck",
      targets: ["FirebaseAppCheckDeps"]
    ),
  ],
  targets: [
    .target(
      name: "NearbyConnections",
      dependencies: ["NearbyCoreAdapter"],
      path: "Sources/NearbyConnections",
      linkerSettings: [
        .linkedLibrary("c++"),
        .linkedFramework("CoreBluetooth"),
        .linkedFramework("CoreLocation"),
        .linkedFramework("Network"),
        .linkedFramework("NetworkExtension"),
        .linkedFramework("Security"),
        .linkedFramework("SystemConfiguration"),
      ]
    ),
    .target(
      name: "FirebaseMessagingDeps",
      dependencies: [
        "FBLPromises",
        "FirebaseCore",
        "FirebaseCoreInternal",
        "FirebaseInstallations",
        "GoogleUtilities",
        "nanopb",
        "FirebaseMessaging",
        "GoogleDataTransport",
      ],
      path: "Sources/FirebaseMessagingDeps",
      publicHeadersPath: ".",
      linkerSettings: [
        .linkedLibrary("c++"),
        .linkedLibrary("sqlite3"),
        .linkedLibrary("z"),
        .linkedFramework("CoreTelephony"),
        .linkedFramework("Security"),
        .linkedFramework("SystemConfiguration"),
      ]
    ),
    .target(
      name: "FirebaseAppCheckDeps",
      dependencies: [
        "FBLPromises",
        "FirebaseCore",
        "FirebaseCoreInternal",
        "FirebaseInstallations",
        "GoogleUtilities",
        "nanopb",
        "AppCheckCore",
        "FirebaseAppCheck",
        "FirebaseAppCheckInterop",
        "RecaptchaInterop",
      ],
      path: "Sources/FirebaseAppCheckDeps",
      publicHeadersPath: ".",
      linkerSettings: [
        .linkedLibrary("c++"),
        .linkedLibrary("z"),
        .linkedFramework("Security"),
        .linkedFramework("SystemConfiguration"),
      ]
    ),

    // Prebuilt static XCFrameworks hosted as GitHub Release assets
    .binaryTarget(
      name: "NearbyCoreAdapter",
      url: "https://github.com/openblau/flashpaper/releases/download/ios-deps-firebase-13.3.0-nearby-a972054/NearbyCoreAdapter.xcframework.zip",
      checksum: "469238e5a54fccfc6809b84e7b9227da3bc420697a71e74a327d5473eee503e1"
    ),
    .binaryTarget(
      name: "AppCheckCore",
      url: "https://github.com/openblau/flashpaper/releases/download/ios-deps-firebase-13.3.0-nearby-a972054/AppCheckCore.xcframework.zip",
      checksum: "cbac5fe8301a60d07dad7a37d7eab96cb95bdd63f18e9f457de8626fbf78f19a"
    ),
    .binaryTarget(
      name: "FBLPromises",
      url: "https://github.com/openblau/flashpaper/releases/download/ios-deps-firebase-13.3.0-nearby-a972054/FBLPromises.xcframework.zip",
      checksum: "25c275e2518fc5f106d7477eec8b7402c482464eff32d703e69364800def0c62"
    ),
    .binaryTarget(
      name: "FirebaseAppCheck",
      url: "https://github.com/openblau/flashpaper/releases/download/ios-deps-firebase-13.3.0-nearby-a972054/FirebaseAppCheck.xcframework.zip",
      checksum: "d69ab1687291e6b65a818906dfeb88318ce14335f6fef33898c750a801a31d8a"
    ),
    .binaryTarget(
      name: "FirebaseAppCheckInterop",
      url: "https://github.com/openblau/flashpaper/releases/download/ios-deps-firebase-13.3.0-nearby-a972054/FirebaseAppCheckInterop.xcframework.zip",
      checksum: "789f968308fd6c5921106936af7f3f709d01c0f052c19206b4117f0c289c732f"
    ),
    .binaryTarget(
      name: "FirebaseCore",
      url: "https://github.com/openblau/flashpaper/releases/download/ios-deps-firebase-13.3.0-nearby-a972054/FirebaseCore.xcframework.zip",
      checksum: "9762a7ae9a368f945755df99ddbebda9e14b9add47b6074af8270263d2d6878e"
    ),
    .binaryTarget(
      name: "FirebaseCoreInternal",
      url: "https://github.com/openblau/flashpaper/releases/download/ios-deps-firebase-13.3.0-nearby-a972054/FirebaseCoreInternal.xcframework.zip",
      checksum: "40905afa1bf603b9abd8c4a0cc70d77d1969aa73739c42bb6108988b6118d11a"
    ),
    .binaryTarget(
      name: "FirebaseInstallations",
      url: "https://github.com/openblau/flashpaper/releases/download/ios-deps-firebase-13.3.0-nearby-a972054/FirebaseInstallations.xcframework.zip",
      checksum: "a16d4b36bf8ed5f64ab4d7e98d677d515e9e1e2c3c5a8bccda26afdd6afbd929"
    ),
    .binaryTarget(
      name: "FirebaseMessaging",
      url: "https://github.com/openblau/flashpaper/releases/download/ios-deps-firebase-13.3.0-nearby-a972054/FirebaseMessaging.xcframework.zip",
      checksum: "b25f76f22349d214a6d099a11af307a405d0d98433a5deed75088708991f7129"
    ),
    .binaryTarget(
      name: "GoogleDataTransport",
      url: "https://github.com/openblau/flashpaper/releases/download/ios-deps-firebase-13.3.0-nearby-a972054/GoogleDataTransport.xcframework.zip",
      checksum: "a2d5397ac81dc180800ba569e6d8b322c97e2764bca3da24584056ecc3ddd57a"
    ),
    .binaryTarget(
      name: "GoogleUtilities",
      url: "https://github.com/openblau/flashpaper/releases/download/ios-deps-firebase-13.3.0-nearby-a972054/GoogleUtilities.xcframework.zip",
      checksum: "9f59f4732751ced7f69ea7efee000e64d7e7fba1895b5857984afdaa16f805d0"
    ),
    .binaryTarget(
      name: "nanopb",
      url: "https://github.com/openblau/flashpaper/releases/download/ios-deps-firebase-13.3.0-nearby-a972054/nanopb.xcframework.zip",
      checksum: "b15bcaf0445199d28ca554f8ca757a6fa2916922f2c5c8c16ae89738df76f46e"
    ),
    .binaryTarget(
      name: "RecaptchaInterop",
      url: "https://github.com/openblau/flashpaper/releases/download/ios-deps-firebase-13.3.0-nearby-a972054/RecaptchaInterop.xcframework.zip",
      checksum: "22880b201ca7756425771de399903ed74c7936526d257f87f64cb5d7c5e777fd"
    ),
  ]
)
