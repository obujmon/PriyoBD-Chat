# PriyoBD Chat — Android app

Free native Android IRC client for [PriyoBD](https://priyobd.com), the
Bangladesh / Bengali chat community for people in Bangladesh and Bengali
speakers worldwide.

- Website: https://priyobd.com
- Server: `irc.priyobd.com:6697` (TLS)
- Main channel: `#Bangladesh`
- Package: `com.priyobd.chat`, version 1.8.4 (versionCode 22), minSdk 26, targetSdk 34
- No third-party libraries; Java only. NickServ password is never saved.

## Build

Needs JDK 17 and Android SDK platform 34 + build-tools 34.0.0:

```sh
export ANDROID_HOME=/path/to/android-sdk
./build.sh
```

`build.sh` signs with a locally generated debug keystore for testing.
For a public release, sign with your own release keystore (never commit it).

## License

MIT — see [LICENSE](LICENSE).
