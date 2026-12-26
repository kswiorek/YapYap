// swift-tools-version:5.9
import PackageDescription

// The prebuilt frameworks the Kotlin core links against, in place of their own packages: the manifest webrtc-sdk/Specs
// ships at this version does not load. LibTor is not here: Gradle provides it (build/kmp-tor-resource).
let package = Package(
    name: "NativeFrameworks",
    platforms: [.iOS(.v17)],
    products: [
        .library(name: "WebRTC", targets: ["WebRTC"]),
        .library(name: "SQLCipher", targets: ["SQLCipher"]),
    ],
    targets: [
        // The version ktor-client-webrtc is built against: change it only with ktor's.
        .binaryTarget(
            name: "WebRTC",
            url: "https://github.com/webrtc-sdk/Specs/releases/download/137.7151.04/WebRTC.xcframework.zip",
            checksum: "d8e3cae48e96dc0e6acc8ab485d5b51971c058524d0f42abbda0309a0ead2e4e"
        ),
        .binaryTarget(
            name: "SQLCipher",
            url: "https://github.com/sqlcipher/SQLCipher.swift/releases/download/4.22.0/SQLCipher.xcframework.zip",
            checksum: "6f9bb444b0044ef5d05dd4fdcc85c0b4d4b5ce4ed938d7b6684c6b23fd4d960a"
        ),
    ]
)
