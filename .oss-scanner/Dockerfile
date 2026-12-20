# Image used by Anthropic's OSS Scanner (https://github.com/anthropics/oss-scanner) to audit eclair.
#
# This is not the image we ship: see the Dockerfile at the root of the repository for that one. The scanner uses
# the repository as build context, expects the checkout in /src, and analyses the project without any network
# access once this image is built. Everything that the build and the tests need must thus be fetched here:
#  - maven itself (through the maven wrapper) and every dependency and plugin
#  - the bitcoind binary that our tests run in regtest mode, which maven downloads and unpacks in eclair-core/target
#
# Build it from the root of the repository: docker build -f .oss-scanner/Dockerfile .

FROM eclipse-temurin:21-jdk-noble

ENV DEBIAN_FRONTEND=noninteractive

RUN apt-get update && apt-get install -y --no-install-recommends \
      bash ca-certificates curl git jq procps python3 unzip \
    && rm -rf /var/lib/apt/lists/*

# Scanner contract: the checkout lives inside the image, at /src.
COPY . /src
WORKDIR /src

# We build every module and compile the tests without running them. We use `install` instead of `package` to be
# able to build or test a single module afterwards (e.g. -pl eclair-node), and we don't use `-Dmaven.test.skip`
# because it would skip downloading bitcoind. The .git directory isn't part of the build context, which is why
# we must provide a commit id.
RUN ./mvnw -B install -DskipTests -Dgit.commit.id=notag -Dgit.commit.id.abbrev=notag

# From now on maven must not use the network: this is how the scan runs, and it fails fast instead of waiting
# for connections that will never succeed.
# Some of our tests need internet access (they query block explorers and DNS servers): they are tagged with
# `external-api` and must never run here, neither while building this image nor during the scan, so we exclude
# them from every maven invocation.
# NB: we must use MAVEN_CONFIG, the maven wrapper ignores MAVEN_ARGS.
ENV MAVEN_CONFIG="-o -DtagsToExclude=external-api"

# We run some of our tests to check that the image works offline: every suite in the channel states, crypto,
# wire, router and transactions packages (and their sub-packages), and one suite that starts bitcoind. We don't
# run all the tests, it would take too long, and none of these needs internet access. A failing test must not
# fail the build.
RUN ./mvnw -B test -pl eclair-core \
      -DwildcardSuites=fr.acinq.eclair.channel.states,fr.acinq.eclair.crypto,fr.acinq.eclair.wire,fr.acinq.eclair.router,fr.acinq.eclair.transactions \
      -Dsuites='fr.acinq.eclair.blockchain.fee.BitcoinCoreFeeProviderSpec' \
    || echo "WARNING: some tests failed"

CMD ["bash"]
