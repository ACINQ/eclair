# Threat model: eclair

Eclair is a Lightning Network node written in Scala (Akka actors, JVM). It holds bitcoin in payment channels, speaks the BOLT peer-to-peer protocol, sends, receives and relays payments, tracks the public channel graph, and publishes and monitors the on-chain transactions that settle channels. It is also run as a Lightning Service Provider for mobile wallets, which relies on features such as splicing, on-the-fly funding, fee credit, zero-conf and trampoline relay.

A Lightning node is an online hot wallet that must stay online to enforce its channels on-chain. We care first about anything that lets a remote party take or destroy funds, then about anything that takes the node offline.

## Where untrusted input enters

**The Lightning peer wire (main attack surface).** Anyone on the internet can connect to the listening port (`io/Server.scala`) and perform the BOLT 8 Noise handshake (`crypto/TransportHandler.scala`, `crypto/Noise.scala`). Messages are decoded with scodec codecs in `wire/protocol/` (`LightningMessageCodecs.scala` and the `*Tlv.scala` files): every codec there is reachable by an attacker. Decoded messages go through `io/PeerConnection.scala` and `io/Peer.scala` to the channel state machine in `channel/fsm/`.

- A connected peer is not a trusted peer. It may be hostile, send messages out of order, lie, stop reading from its socket, or disconnect at the worst moment.
- A peer does not need a channel to connect. The number of incoming connections from peers without channels is bounded (`peer-connection.max-no-channels`), but each of them can send gossip queries, onion messages, channel open requests and channel-scoped messages.
- A peer with a channel has put funds at risk, but controls half of every protocol exchange: channel opening (single and dual funding), interactive transaction construction (`channel/fund/`), splicing, quiescence, commitment updates, closing, and channel reestablishment after a reconnection.

**Onions.** Payment onions (`crypto/Sphinx.scala`, `wire/protocol/PaymentOnion.scala`, `payment/PaymentPacket.scala`), trampoline onions, blinded routes (`wire/protocol/RouteBlinding.scala`) and onion messages (`message/`, `io/MessageRelay.scala`) are built by an arbitrary remote sender, not by the peer that delivers them. Their payloads decide amounts, expiries and the next hop.

**Gossip.** Channel and node announcements, channel updates and gossip queries (`router/Router.scala`, `router/Validation.scala`, `router/Sync.scala`) are relayed by peers who may lie about what they received. Replies to gossip queries are much larger than the queries.

**Invoices and offers.** BOLT 11 invoices, BOLT 12 offers, invoice requests and invoices (`payment/Bolt11Invoice.scala`, `payment/Bolt12Invoice.scala`, `wire/protocol/OfferCodecs.scala`, `payment/offer/`) are written by remote nodes: they reach us through onion messages, or through the operator who pastes them.

**Peer storage.** Peers that we provide storage to send us opaque blobs that we store and send back (`wire/protocol/PeerStorageTlv.scala`).

**The chain.** Eclair trusts its own Bitcoin Core node (`blockchain/bitcoind/`, RPC and ZMQ) for blocks, transactions and fee estimates. It is not trusted with keys (see "Out of scope"). The content of blocks and of the mempool is still influenced by attackers: confirmations, reorgs, conflicting spends, replacement and pinning. The blockchain watchdogs (`blockchain/watchdogs/`) fetch headers from third-party sources, which are untrusted.

**Cluster mode.** In a cluster (`eclair-front`, `docs/Cluster.md`), front servers handle peer connections and gossip, and talk to the backend over Akka remoting (`remote/`). The link between front and backend is a trusted internal network. Peer messages that arrive through a front are exactly as untrusted as on a single node, and a front is itself directly exposed to the internet.

## Experimental features are fully in scope

Three features are experimental or disabled by default, but we run them in production and want them audited as thoroughly as the rest:

- **Splicing** (`channel/fsm/Channel.scala`, `channel/fund/`, `channel/Commitments.scala`): quiescence, interactive construction of the splice transaction, several active commitments at once, RBF of a splice, `splice_locked` and channel reestablishment in the middle of a splice. Both the official and the prototype feature bits are in scope.
- **Trampoline** (`payment/relay/NodeRelay.scala`, `payment/relay/NodeRelayer.scala`, `payment/send/`, `wire/protocol/PaymentOnion.scala`): we relay a payment whose inner onion was built by the sender, and find the route and pay the fees for the next trampoline hop ourselves. Amounts, fees and expiries must be conserved between what we receive and what we send, across multi-part payments and retries.
- **On-the-fly funding** (`payment/relay/OnTheFlyFunding.scala`, `wire/protocol/OnTheFlyFundingTlv.scala`, `wire/protocol/LiquidityAds.scala`), with liquidity ads and fee credit: we fund a channel or a splice to relay a payment to a peer that lacks inbound liquidity, and are paid for it from the relayed HTLCs or from the peer's fee credit. We must never fund without being paid, never release the preimage upstream before the funding is safe, and never let a peer make us lock or spend on-chain funds for free.

Do not lower the rating of an issue because it needs one of these features to be enabled: rate it as if it were on by default.

## Components that matter most

Ordered by the damage a mistake causes.

1. **Commitments and channel state** (`channel/Commitments.scala`, `channel/Helpers.scala`, `channel/fsm/`, `transactions/`). A signature given for an unintended state, a revocation that leaves an old state unpunishable, balance, fee, reserve or dust accounting that does not add up, a signature checked against a transaction that differs from the one published.
2. **Funding and splicing** (`channel/fund/InteractiveTxBuilder.scala`, `channel/fsm/ChannelOpenDualFunded.scala`, `payment/relay/OnTheFlyFunding.scala`, liquidity ads, fee credit). We contribute our own inputs to transactions built with the peer: we must never sign a transaction that pays more than agreed, never consider a channel usable before it is safe, and never give liquidity or credit that was not paid for. This includes zero-conf and zero-reserve channels.
3. **Payment relay** (`payment/relay/`). Amounts and expiries must be conserved across the incoming and outgoing HTLCs, with the fee as the only difference. An outgoing HTLC must never be fulfilled downstream without us being able to claim the incoming one, and an incoming HTLC must never be failed while its outgoing HTLC can still be fulfilled. This must hold across restarts (`PostRestartHtlcCleaner.scala`) and for trampoline and blinded payments.
4. **On-chain enforcement** (`channel/publish/`, `channel/fsm/ErrorHandlers.scala`, `blockchain/bitcoind/ZmqWatcher.scala`). Every output we can claim after a force-close or a revoked commitment must be claimed before its timelock, across reorgs, conflicting spends, fee bumps and restarts.
5. **Peer connection and message handling** (`io/`, `crypto/TransportHandler.scala`, `wire/protocol/`). Messages must only affect channels shared with the authenticated peer. Decoding and buffering must be bounded.
6. **Keys and signing** (`crypto/keymanager/`, `crypto/NonceGenerator.scala`). Key derivation, per-commitment secrets, and musig2 nonces for taproot channels: reusing a nonce for two different signatures reveals the key.
7. **Receiving and sending payments** (`payment/receive/`, `payment/send/`, `payment/offer/`). A preimage must only be released for a payment that satisfies the invoice. A sent payment must respect the amount, fee and expiry limits set by the payer.
8. **Gossip and path-finding** (`router/`). Lower stakes: bad data wastes resources or biases routes, but must not crash the node or exhaust its memory.
9. **Persistence** (`db/`). The database is trusted, but channel state must be durably stored before the corresponding messages are sent, and data written by an older version must still be readable.

## How we rate severity

We rate on three criteria, in decreasing order of importance: the ability to steal funds, the practicality of the attack, and the ability to cause loss of funds without theft. The table gives defaults; a report that argues for another rating with evidence gets the argued rating.

| Class | Rating |
| --- | --- |
| A remote party steals channel or wallet funds without unusual prerequisites: an unpunishable revoked commitment, a signature over the wrong transaction, a relayed payment that we pay but cannot claim, liquidity or credit obtained without paying | **Critical** |
| Theft that is real but hard to carry out: it needs a miner, a specific race, or a rare configuration | **High** |
| Any peer can crash or halt the node, or exhaust its memory: all channels go offline at once, and HTLCs may time out while we are down. This holds whether or not the peer has a channel | **High** at least; **Critical** with a demonstrated path to losing funds |
| A peer can trigger an exception in a channel that is not a `ChannelException` | **High** |
| A peer makes us lose funds without gaining them (burning fees, forcing unfavourable on-chain transactions, locking funds for a very long time), at little cost to itself | **Medium** to **High**, depending on amount and cost |
| A peer forces the closing of its own channel with us, or makes one channel unusable, at a cost to us that is larger than the normal cost of a force-close | **Medium** |
| Denial of service that only affects the attacker's own connection or channel, or that needs sustained resources comparable to its effect | **Low** |
| Privacy leaks beyond what the protocol already reveals (for example identifying the recipient of a blinded payment, or leaking private channels through gossip) | **Medium** |
| Missing validation or hardening with no demonstrated consequence | **Low** or informational |

An exception in a channel that is not a `ChannelException` goes through `channel.unhandled-exception-strategy`: by default it force-closes that channel, and operators may configure it to stop the node instead.

In general, an attack that only needs a TCP connection ranks above one that needs a funded channel, and an attack that works in the default configuration ranks above one that needs a non-default one. State the prerequisites: whether a channel is needed, which features must be enabled, and what the attack costs.

## Out of scope and known non-issues

- **Known protocol-level issues**, unless eclair departs from the BOLTs or from a mitigation it implements: channel jamming, a counterparty holding HTLCs until they expire, probing and balance discovery, transaction pinning and replacement cycling, the fee exposure of non-anchor channels, a counterparty force-closing its own channel, timing and traffic analysis.
- **The HTTP API** (`eclair-node/src/main/scala/fr/acinq/eclair/api/`). It is disabled by default, binds to localhost and is reserved to the node operator. Do not report issues in the API itself: its handlers, authentication, serialization or parameters. Data that a remote party wrote and that the operator passes through the API (an invoice, an offer) is still untrusted, and what the node does with it is in scope.
- **Trusted parties.** The operator, the database and filesystem, the configuration files, the seed, and plugins (they run inside the node's JVM with full access). An attack that starts from one of these is not a vulnerability.
- **Bitcoin Core, for chain data only.** It is trusted for blocks, confirmations, mempool content and fee estimates: do not report attacks where it lies about the chain. It is **not** trusted with funds. In a typical production setup eclair manages the on-chain keys itself (`docs/ManagingBitcoinCoreKeys.md`) and Bitcoin Core only holds a watch-only wallet, possibly on a less secure host. Eclair must then verify everything it signs: a transaction, PSBT, address or derivation path returned by Bitcoin Core that makes eclair sign away wallet funds is in scope (`crypto/keymanager/LocalOnChainKeyManager.scala`).
- **The cluster link.** A malicious front or backend, or an attacker on the internal network between them, is out of scope.
- **Other features that are disabled by default** are in scope, but say so in the report: the rating depends on it. This does not apply to the experimental features listed above, which are rated as if they were enabled.
- **Deliberate trust trade-offs** that are documented: zero-conf channels trust the funder not to double-spend, and zero-reserve channels remove the counterparty's penalty incentive on purpose. On-the-fly funding with `from_future_htlc` funds the peer before it pays, trusting it to accept the HTLCs that carry the fees; we bound that loss with `max-suspicious-peers`. Report cases where these are granted to a peer that was not meant to get them, not the trade-off itself.
- **Test code, documentation and build files**: `src/test/`, `docs/`, `contrib/`, `monitoring/`.
- **Dependencies** (Akka, scodec, bitcoin-lib, secp256k1, JDBC drivers). Report how eclair uses them, not their internals.

## How to exercise it

The scan image (`.oss-scanner/Dockerfile`) has a Java 21 JDK, the checkout at `/src` with every module built, and Maven in offline mode with all dependencies downloaded. Tests tagged `external-api` (the `blockchain/watchdogs/` specs) need internet access and are excluded through `MAVEN_CONFIG`: do not run them.

- Run one test suite: `./mvnw test -pl eclair-core -Dsuites='*<TestClassName>'`.
- Tests that extend `BitcoindService` start the Bitcoin Core binary unpacked in `eclair-core/target/` in regtest.

The cheapest routes to a reproducer, in `eclair-core/src/test/scala/fr/acinq/eclair/`:

- **Channel state machine:** `channel/states/ChannelStateTestsHelperMethods.scala` connects two in-memory channels (`alice` and `bob`) through pipes, with helpers such as `reachNormal`, `addHtlc` and `crossSign`. The suites under `channel/states/` cover each state; most protocol bugs can be shown by adding a test there, playing the malicious peer by sending hand-built messages.
- **Wire codecs:** the specs under `wire/protocol/` decode hex strings; a decoding bug only needs the bytes.
- **Peer connection and transport:** `io/PeerConnectionSpec.scala`, `io/PeerSpec.scala`, `crypto/TransportHandlerSpec.scala`.
- **Relay and payments:** `payment/relay/` and `payment/` specs, which use test probes in place of channels.
- **Gossip:** `router/RoutingSyncSpec.scala`, `router/RouterSpec.scala`.
- **Several nodes with a real chain:** `integration/` (slower).

## What a useful report contains

1. The entry point, named precisely: the wire message and the handler that receives it.
2. The prerequisites: channel or not, features and configuration, cost to the attacker.
3. The state before, the messages sent in order, and the state after.
4. A reproducer, ideally a ScalaTest case in the existing suites.
5. The consequence, in funds or availability, and the rating you derive from the table above.

Reports are often wrong about line numbers or about checks that exist elsewhere: verify each step of the root cause against the code before reporting. Keep patches minimal, and say if a fix changes what we send on the wire.
