{
    "version": "{{projectVersion}}",
    "description": "{{projectDescription}}",
    "homepage": "{{projectLinkHomepage}}",
    "license": {
        "identifier": "{{projectLicense}}",
        "url": "{{projectLinkLicense}}"
    },
    "architecture": {
        "64bit": {
            "url": "{{distributionUrl}}",
            "hash": "{{distributionChecksumSha256}}",
            "extract_dir": "PFiles64\\JCommander"
        }
    },
    "bin": "JCommander.exe",
    "shortcuts": [
        [
            "JCommander.exe",
            "JCommander"
        ]
    ],
    "checkver": "github",
    "autoupdate": {
        "architecture": {
            "64bit": {
                "url": "{{scoopAutoupdateUrl}}"
            }
        },
        "hash": {
            "url": "$baseurl/checksums_sha256.txt"
        }
    }
}
