# Eclair v0.14.10

This is a patch release that contains security hardening fixes.
We highly recommend upgrading, as some of these issues can be exploited by malicious nodes.

Many thanks to [project-loupe](https://github.com/project-loupe), @tcp-raw and Yofune Press for their responsible disclosures.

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

- [9c7d1bb](https://github.com/ACINQ/eclair/commit/9c7d1bb07413ea74646c14e2bb9681fc6d9a3efc) Back to dev (#3464)
- [1cf82a0](https://github.com/ACINQ/eclair/commit/1cf82a06e21a62fae5d216f88c3b5599c2c4e0e7) Fix CI tests with latest bitcoin core (#3466)
- [3dbfd4a](https://github.com/ACINQ/eclair/commit/3dbfd4a9569d14203a65a238c12662b7281c0703) Drop deprecated bitcoin rpc replaceable option (#3469)
- [86808b9](https://github.com/ACINQ/eclair/commit/86808b943cb2e25226326d4ef55d967ee269349f) Add oss-scanner Dockerfile and threat model (#3467)
- [cae799b](https://github.com/ACINQ/eclair/commit/cae799b1cca3d4ec49469671dc3550486a66297b) Reject htlcs above the maximum amount of bitcoin (#3472)
- [00d746f](https://github.com/ACINQ/eclair/commit/00d746f33dad291255d0b04f523e72af7433bfa6) Reject interactive-tx amounts above max money (#3473)
- [748ed51](https://github.com/ACINQ/eclair/commit/748ed51d828eec2430a8d8271f33660ee6d79bba) Saturate the difference between cltv expiries (#3475)
- [566ec8d](https://github.com/ACINQ/eclair/commit/566ec8d606327c474301fa4e9ecb7462640deab7) Retry slow bitcoind answers when starting tests (#3476)
