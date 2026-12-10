# Eclair v0.14.9

This is a patch release that contains security hardening fixes.
We highly recommend upgrading, as some of these issues can be exploited by malicious nodes.

Many thanks to [project-loupe](https://github.com/project-loupe), Rowan Baird, fuddleyu, @DicksonWu654, @iblitzc0de and @tcp-raw for their responsible disclosures.

## Verifying signatures

You will need `gpg` and our release signing key E04E48E72C205463. Note that you can get it:

- from our website: https://acinq.co/pgp/drouinf2.asc
- from github user @sstone, a committer on eclair: https://api.github.com/users/sstone/gpg_keys

To import our signing key:

```sh
$ gpg --import drouinf2.asc
```

To verify the release file checksums and signatures:

```sh
$ gpg -d SHA256SUMS.asc > SHA256SUMS.stripped
$ sha256sum -c SHA256SUMS.stripped
```

## Building

Eclair builds are deterministic. To reproduce our builds, please use the following environment (*):

- Ubuntu 26.04.1
- Adoptium OpenJDK 21.0.12.1

Then use the following command to generate the eclair-node packages:

```sh
./mvnw clean install -DskipTests
```

That should generate `eclair-node/target/eclair-node-<version>-XXXXXXX-bin.zip` with sha256 checksums that match the one we provide and sign in `SHA256SUMS.asc`

(*) You may be able to build the exact same artefacts with other operating systems or versions of JDK 21, we have not tried everything.

## Upgrading

This release is fully compatible with previous eclair versions. You don't need to close your channels, just stop eclair, upgrade and restart.

## Changelog

- [835942d](https://github.com/ACINQ/eclair/commit/835942d31c3f3da626ec8a78013c37b213dc7933) Back to dev (#3450)
- [fc831cc](https://github.com/ACINQ/eclair/commit/fc831cc4a9e23d7685d0ae5c25b0b977854a359f) Reject Bolt 12 invoice requests with overflowing or zero quantity (#3452)
- [cb7ec9c](https://github.com/ACINQ/eclair/commit/cb7ec9c4752e774ec70d4ba79993f7761db97865) Use bitcoin-lib 0.51 (#3453)
- [28a1b29](https://github.com/ACINQ/eclair/commit/28a1b29abf48e65d89b861071fc3c375ab8a9488) Forget remote shutdown when discarding unsigned htlcs (#3455)
- [2a0a6d4](https://github.com/ACINQ/eclair/commit/2a0a6d4bf8957df4b162c176452f55ff1574fe0d) Ignore `closing_sig` when we haven't sent `closing_complete` (#3456)
- [fa0142f](https://github.com/ACINQ/eclair/commit/fa0142fd45539569dc481316209734d825b242c8) Reject closing fees greater than the channel capacity (#3458)
- [624dd43](https://github.com/ACINQ/eclair/commit/624dd43e81724774f7cf719d6ad7561f1f00c574) Reject revocation secrets that don't match previous ones (#3459)
- [ec76a2c](https://github.com/ACINQ/eclair/commit/ec76a2c29d425001efc3c11b266f70176b47c41e) Don't throw on invalid remote `tx_signatures` (#3460)
- [61d874f](https://github.com/ACINQ/eclair/commit/61d874fe40383899cc1a69a9864806951d722fed) Bound the number of `commit_sig` without revocation (#3461)
- [0d5ce28](https://github.com/ACINQ/eclair/commit/0d5ce287bf9d49ebb9adfff99d98b4d15bec412b) Reject public taproot channels with the phoenix channel type (#3462)
