/*
 * Copyright 2019 ACINQ SAS
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package fr.acinq.eclair.channel.states.e

import akka.actor.ActorRef
import akka.testkit.{TestFSMRef, TestProbe}
import com.softwaremill.quicklens.ModifyPimp
import fr.acinq.bitcoin.ScriptFlags
import fr.acinq.bitcoin.scalacompat.Crypto.{PrivateKey, PublicKey}
import fr.acinq.bitcoin.scalacompat.{ByteVector32, Transaction}
import fr.acinq.eclair.TestConstants.{Alice, Bob}
import fr.acinq.eclair.blockchain.bitcoind.ZmqWatcher._
import fr.acinq.eclair.blockchain.fee.FeeratesPerKw
import fr.acinq.eclair.blockchain.{CurrentBlockHeight, CurrentFeerates}
import fr.acinq.eclair.channel._
import fr.acinq.eclair.channel.fsm.Channel
import fr.acinq.eclair.channel.publish.TxPublisher.PublishFinalTx
import fr.acinq.eclair.channel.states.ChannelStateTestsBase.PimpTestFSM
import fr.acinq.eclair.channel.states.{ChannelStateTestsBase, ChannelStateTestsTags}
import fr.acinq.eclair.reputation.Reputation
import fr.acinq.eclair.testutils.PimpTestProbe.convert
import fr.acinq.eclair.transactions.Transactions._
import fr.acinq.eclair.wire.protocol._
import fr.acinq.eclair.{BlockHeight, CltvExpiry, CltvExpiryDelta, MilliSatoshiLong, RealShortChannelId, TestConstants, TestKitBaseClass, TestUtils, randomBytes32, randomBytes64}
import org.scalatest.funsuite.FixtureAnyFunSuiteLike
import org.scalatest.{Outcome, Tag}

import scala.concurrent.duration._

/**
 * Created by PM on 05/07/2016.
 */

class OfflineStateSpec extends TestKitBaseClass with FixtureAnyFunSuiteLike with ChannelStateTestsBase {

  type FixtureParam = SetupFixture

  /** If set, do not close channel in case of a fee mismatch when disconnected */
  val DisableOfflineMismatch = "disable_offline_mismatch"
  /** If set, channel_update will be ignored */
  val IgnoreChannelUpdates = "ignore_channel_updates"

  override def withFixture(test: OneArgTest): Outcome = {
    val aliceParams = Alice.nodeParams
      .modify(_.onChainFeeConf.closeOnOfflineMismatch).setToIf(test.tags.contains(DisableOfflineMismatch))(false)
    val setup = init(nodeParamsA = aliceParams, tags = test.tags)
    import setup._
    within(30 seconds) {
      reachNormal(setup, tags = test.tags)
      if (test.tags.contains(IgnoreChannelUpdates)) {
        setup.alice2bob.ignoreMsg({ case _: ChannelUpdate => true })
        setup.bob2alice.ignoreMsg({ case _: ChannelUpdate => true })
      }
      awaitCond(alice.stateName == NORMAL)
      awaitCond(bob.stateName == NORMAL)
      withFixture(test.toNoArgTest(setup))
    }
  }

  private def lastFundingLockedTlvs(commitments: Commitments): Set[ChannelReestablishTlv] = {
    commitments.lastLocalLocked_opt.map(c => {
      val retransmitAnnSigs = commitments.announceChannel
      ChannelReestablishTlv.MyCurrentFundingLockedTlv(c.fundingTxId, retransmitAnnSigs)
    }).toSet
  }

  test("reconnect after creating channel", Tag(IgnoreChannelUpdates)) { f =>
    import f._

    disconnect(alice, bob)
    reconnect(alice, bob, alice2bob, bob2alice)
    val channelId = alice2bob.expectMsgType[ChannelReestablish].channelId
    alice2bob.forward(bob)
    bob2alice.expectMsgType[ChannelReestablish]
    bob2alice.forward(alice)

    // The channel is ready to process payments.
    alicePeer.fishForMessage() {
      case e: ChannelReadyForPayments =>
        assert(e.fundingTxIndex == 0)
        assert(e.channelId == channelId)
        true
      case _ => false
    }
    bobPeer.fishForMessage() {
      case e: ChannelReadyForPayments =>
        assert(e.fundingTxIndex == 0)
        assert(e.channelId == channelId)
        true
      case _ => false
    }
  }

  test("re-send lost htlc and signature after first commitment", Tag(IgnoreChannelUpdates)) { f =>
    import f._
    // alice         bob
    //   |            |
    //   |--- add --->|
    //   |--- sig --X |
    //   |            |
    val sender = TestProbe()
    alice ! CMD_ADD_HTLC(sender.ref, 1000000 msat, ByteVector32.Zeroes, CltvExpiryDelta(144).toCltvExpiry(currentBlockHeight), TestConstants.emptyOnionPacket, None, Reputation.Score.max(accountable = false), None, localOrigin(sender.ref))
    val htlc = alice2bob.expectMsgType[UpdateAddHtlc]
    // bob receives the htlc
    alice2bob.forward(bob)
    alice ! CMD_SIGN()
    val sig = alice2bob.expectMsgType[CommitSig]
    // bob doesn't receive the sig
    disconnect(alice, bob)

    val (aliceCurrentPerCommitmentPoint, bobCurrentPerCommitmentPoint) = reconnect(alice, bob, alice2bob, bob2alice)
    val reestablishA = alice2bob.expectMsg(ChannelReestablish(htlc.channelId, 1, 0, PrivateKey(ByteVector32.Zeroes), aliceCurrentPerCommitmentPoint, TlvStream(lastFundingLockedTlvs(alice.commitments))))
    val reestablishB = bob2alice.expectMsg(ChannelReestablish(htlc.channelId, 1, 0, PrivateKey(ByteVector32.Zeroes), bobCurrentPerCommitmentPoint, TlvStream(lastFundingLockedTlvs(bob.commitments))))
    alice2bob.forward(bob, reestablishA)
    bob2alice.forward(alice, reestablishB)
    alice2bob.expectMsgType[ChannelReady]
    bob2alice.expectMsgType[ChannelReady]

    // alice will re-send the update and the sig
    alice2bob.expectMsg(htlc)
    alice2bob.expectMsg(sig)
    alice2bob.forward(bob, htlc)
    alice2bob.forward(bob, sig)

    // and bob will reply with a revocation
    val rev = bob2alice.expectMsgType[RevokeAndAck]
    bob2alice.forward(alice, rev)
    // then bob signs
    bob2alice.expectMsgType[CommitSig]
    bob2alice.forward(alice)

    // and alice answers with her revocation which completes the commitment update
    alice2bob.expectMsgType[RevokeAndAck]
    alice2bob.forward(bob)

    alice2bob.expectNoMessage(100 millis)
    bob2alice.expectNoMessage(100 millis)

    awaitCond(alice.stateData.asInstanceOf[DATA_NORMAL].commitments.changes.localNextHtlcId == 1)
    awaitCond(bob.stateData.asInstanceOf[DATA_NORMAL].commitments.changes.remoteNextHtlcId == 1)
    awaitCond(alice.stateName == NORMAL)
    awaitCond(bob.stateName == NORMAL)
  }

  test("re-send lost revocation", Tag(IgnoreChannelUpdates)) { f =>
    import f._
    // alice         bob
    //   |            |
    //   |--- add --->|
    //   |--- sig --->|
    //   | X-- rev ---|
    //   | X-- sig ---|
    val sender = TestProbe()
    alice ! CMD_ADD_HTLC(ActorRef.noSender, 1000000 msat, randomBytes32(), CltvExpiryDelta(144).toCltvExpiry(currentBlockHeight), TestConstants.emptyOnionPacket, None, Reputation.Score.max(accountable = false), None, localOrigin(sender.ref))
    val htlc = alice2bob.expectMsgType[UpdateAddHtlc]
    // bob receives the htlc and the signature
    alice2bob.forward(bob, htlc)
    alice ! CMD_SIGN()
    val sigA = alice2bob.expectMsgType[CommitSig]
    alice2bob.forward(bob, sigA)

    // bob received the signature, but alice won't receive the revocation
    val revB = bob2alice.expectMsgType[RevokeAndAck]
    val sigB = bob2alice.expectMsgType[CommitSig]
    bob2alice.expectNoMessage(100 millis)

    disconnect(alice, bob)
    val (aliceCurrentPerCommitmentPoint, bobCurrentPerCommitmentPoint) = reconnect(alice, bob, alice2bob, bob2alice)
    val reestablishA = alice2bob.expectMsg(ChannelReestablish(htlc.channelId, 1, 0, PrivateKey(ByteVector32.Zeroes), aliceCurrentPerCommitmentPoint, TlvStream(lastFundingLockedTlvs(alice.commitments))))
    val reestablishB = bob2alice.expectMsg(ChannelReestablish(htlc.channelId, 2, 0, PrivateKey(ByteVector32.Zeroes), bobCurrentPerCommitmentPoint, TlvStream(lastFundingLockedTlvs(bob.commitments))))
    alice2bob.forward(bob, reestablishA)
    bob2alice.forward(alice, reestablishB)

    // bob re-sends the lost revocation
    bob2alice.expectMsg(revB)
    bob2alice.forward(alice, revB)
    // and a signature
    bob2alice.expectMsg(sigB)

    alice2bob.expectNoMessage(100 millis)
    bob2alice.expectNoMessage(100 millis)

    awaitCond(alice.stateData.asInstanceOf[DATA_NORMAL].commitments.changes.localNextHtlcId == 1)
    awaitCond(bob.stateData.asInstanceOf[DATA_NORMAL].commitments.changes.remoteNextHtlcId == 1)
    awaitCond(alice.stateName == NORMAL)
    awaitCond(bob.stateName == NORMAL)
  }

  /**
   * alice                   bob
   *   |----- add(X) ------->|
   *   |<----- sig/rev ----->|  X is cross-signed
   *   |<---- fail(X) -------|
   *   |<------ sig ---------|
   *   |------- rev -------->|
   *   |------- sig -------->|  alice signs bob's next commitment, without X
   *   |  X------ rev -------|  alice doesn't receive bob's revocation for his commitment containing X
   *   |----- add(A) ---X    |  alice cannot sign A before receiving bob's revocation
   *   |<---- shutdown ------|  alice stays in NORMAL because she has a pending unsigned htlc
   *   |    disconnection    |  A is discarded
   *
   * @return bob's commitment containing X (that should be revoked), X, and the messages bob sends after reconnecting.
   */
  private def disconnectWithPendingRemoteShutdown(f: FixtureParam): (Transaction, UpdateAddHtlc, RevokeAndAck, Shutdown) = {
    import f._

    val (_, htlcX) = addHtlc(50_000_000 msat, alice, bob, alice2bob, bob2alice)
    crossSign(alice, bob, alice2bob, bob2alice)
    val bobCommitTxWithX = bob.signCommitTx()
    failHtlc(htlcX.id, bob, alice, bob2alice, alice2bob)
    bob ! CMD_SIGN()
    bob2alice.expectMsgType[CommitSig]
    bob2alice.forward(alice)
    alice2bob.expectMsgType[RevokeAndAck]
    alice2bob.forward(bob)
    alice2bob.expectMsgType[CommitSig]
    alice2bob.forward(bob)
    val revB = bob2alice.expectMsgType[RevokeAndAck]
    // Alice is still waiting for Bob's revocation: his current commitment contains X.
    assert(alice.stateData.asInstanceOf[DATA_NORMAL].commitments.remoteNextCommitInfo.isLeft)

    alice ! CMD_ADD_HTLC(ActorRef.noSender, 1_000_000 msat, randomBytes32(), CltvExpiryDelta(144).toCltvExpiry(currentBlockHeight), TestConstants.emptyOnionPacket, None, Reputation.Score.max(accountable = false), None, localOrigin(TestProbe().ref))
    alice2bob.expectMsgType[UpdateAddHtlc]
    bob ! CMD_CLOSE(TestProbe().ref, None, None)
    bob2alice.expectMsgType[Shutdown]
    bob2alice.forward(alice)
    awaitCond(alice.stateData.asInstanceOf[DATA_NORMAL].remoteShutdown.nonEmpty)
    assert(alice.stateName == NORMAL)
    alice2bob.expectNoMessage(100 millis)

    disconnect(alice, bob)
    // A is failed upstream when it is discarded on disconnection.
    val settledA = alice2relayer.expectMsgType[RES_ADD_SETTLED[Origin, HtlcResult]]
    assert(settledA.result.isInstanceOf[HtlcResult.DisconnectedBeforeSigned])
    reconnect(alice, bob, alice2bob, bob2alice)
    alice2bob.expectMsgType[ChannelReestablish]
    alice2bob.forward(bob)
    bob2alice.expectMsgType[ChannelReestablish]
    bob2alice.forward(alice)
    // Alice forgets Bob's shutdown: he must retransmit it, and the htlc she was waiting for has been discarded.
    awaitCond(alice.stateName == NORMAL)
    assert(alice.stateData.asInstanceOf[DATA_NORMAL].remoteShutdown.isEmpty)
    assert(alice.stateData.asInstanceOf[DATA_NORMAL].closeStatus_opt.isEmpty)
    // Bob re-sends his revocation and his shutdown.
    bob2alice.expectMsg(revB)
    val shutdownB = bob2alice.expectMsgType[Shutdown]
    (bobCommitTxWithX, htlcX, revB, shutdownB)
  }

  test("re-send lost revocation with pending remote shutdown and discarded unsigned htlcs", Tag(IgnoreChannelUpdates)) { f =>
    import f._

    val (bobCommitTxWithX, htlcX, revB, shutdownB) = disconnectWithPendingRemoteShutdown(f)
    val bobCommitIndexWithX = alice.stateData.asInstanceOf[DATA_NORMAL].commitments.remoteCommitIndex

    // Alice stores Bob's revocation and relays the failure of X upstream.
    bob2alice.forward(alice, revB)
    awaitCond(alice.stateData.asInstanceOf[DATA_NORMAL].commitments.remoteCommitIndex == bobCommitIndexWithX + 1)
    assert(alice.stateData.asInstanceOf[DATA_NORMAL].commitments.remoteNextCommitInfo.isRight)
    assert(alice.stateName == NORMAL)
    val settledX = alice2relayer.expectMsgType[RES_ADD_SETTLED[Origin, HtlcResult]]
    assert(settledX.htlc == htlcX)
    assert(settledX.result.isInstanceOf[HtlcResult.RemoteFail])

    // Alice then receives Bob's shutdown and starts closing the channel.
    bob2alice.forward(alice, shutdownB)
    alice2bob.expectMsgType[Shutdown]
    awaitCond(alice.stateName == NEGOTIATING || alice.stateName == NEGOTIATING_SIMPLE)

    // If Bob publishes his revoked commitment containing X, Alice can claim X.
    alice ! WatchFundingSpentTriggered(bobCommitTxWithX)
    awaitCond(alice.stateName == CLOSING)
    val rcp = alice.stateData.asInstanceOf[DATA_CLOSING].revokedCommitPublished.head
    assert(rcp.commitTx.txid == bobCommitTxWithX.txid)
    assert(rcp.htlcOutputs.size == 1)
  }

  test("re-send lost revocation after shutdown with pending remote shutdown and discarded unsigned htlcs", Tag(IgnoreChannelUpdates)) { f =>
    import f._

    val (_, htlcX, revB, shutdownB) = disconnectWithPendingRemoteShutdown(f)

    // Alice receives Bob's shutdown first: she cannot start closing the channel before receiving his revocation.
    bob2alice.forward(alice, shutdownB)
    alice2bob.expectMsgType[Shutdown]
    awaitCond(alice.stateName == SHUTDOWN)

    // Alice receives Bob's revocation and starts closing the channel.
    bob2alice.forward(alice, revB)
    val settledX = alice2relayer.expectMsgType[RES_ADD_SETTLED[Origin, HtlcResult]]
    assert(settledX.htlc == htlcX)
    assert(settledX.result.isInstanceOf[HtlcResult.RemoteFail])
    awaitCond(alice.stateName == NEGOTIATING || alice.stateName == NEGOTIATING_SIMPLE)
  }

  test("re-send lost signature after revocation", Tag(IgnoreChannelUpdates)) { f =>
    import f._
    // alice         bob
    //   |            |
    //   |--- add --->|
    //   |--- sig --->|
    //   |<--- rev ---|
    //   | X-- sig ---|
    val sender = TestProbe()
    alice ! CMD_ADD_HTLC(ActorRef.noSender, 1000000 msat, randomBytes32(), CltvExpiryDelta(144).toCltvExpiry(currentBlockHeight), TestConstants.emptyOnionPacket, None, Reputation.Score.max(accountable = false), None, localOrigin(sender.ref))
    val htlc = alice2bob.expectMsgType[UpdateAddHtlc]
    // bob receives the htlc and the signature
    alice2bob.forward(bob, htlc)
    alice ! CMD_SIGN()
    val sigA = alice2bob.expectMsgType[CommitSig]
    alice2bob.forward(bob, sigA)

    // bob sends a revocation and a signature
    val revB = bob2alice.expectMsgType[RevokeAndAck]
    val sigB = bob2alice.expectMsgType[CommitSig]
    bob2alice.expectNoMessage(100 millis)

    // alice receives the revocation but not the signature
    bob2alice.forward(alice, revB)
    disconnect(alice, bob)

    {
      val (aliceCurrentPerCommitmentPoint, bobCurrentPerCommitmentPoint) = reconnect(alice, bob, alice2bob, bob2alice)
      val reestablishA = alice2bob.expectMsg(ChannelReestablish(htlc.channelId, 1, 1, revB.perCommitmentSecret, aliceCurrentPerCommitmentPoint, TlvStream(lastFundingLockedTlvs(alice.commitments))))
      val reestablishB = bob2alice.expectMsg(ChannelReestablish(htlc.channelId, 2, 0, PrivateKey(ByteVector32.Zeroes), bobCurrentPerCommitmentPoint, TlvStream(lastFundingLockedTlvs(bob.commitments))))
      alice2bob.forward(bob, reestablishA)
      bob2alice.forward(alice, reestablishB)
    }

    // bob re-sends the lost signature (but not the revocation)
    bob2alice.expectMsg(sigB)

    alice2bob.expectNoMessage(100 millis)
    bob2alice.expectNoMessage(100 millis)

    awaitCond(alice.stateData.asInstanceOf[DATA_NORMAL].commitments.changes.localNextHtlcId == 1)
    awaitCond(bob.stateData.asInstanceOf[DATA_NORMAL].commitments.changes.remoteNextHtlcId == 1)
    awaitCond(alice.stateName == NORMAL)
    awaitCond(bob.stateName == NORMAL)

    // alice         bob
    //   |            |
    //   |--- add --->|
    //   |--- sig --->|
    //   |<--- rev ---|
    //   |<--- sig ---|
    //   |--- rev --X |
    bob2alice.forward(alice, sigB)
    bob2alice.expectNoMessage(100 millis)
    val revA = alice2bob.expectMsgType[RevokeAndAck]
    disconnect(alice, bob)

    {
      val (aliceCurrentPerCommitmentPoint, bobCurrentPerCommitmentPoint) = reconnect(alice, bob, alice2bob, bob2alice)
      val reestablishA = alice2bob.expectMsg(ChannelReestablish(htlc.channelId, 2, 1, revB.perCommitmentSecret, aliceCurrentPerCommitmentPoint, TlvStream(lastFundingLockedTlvs(alice.commitments))))
      val reestablishB = bob2alice.expectMsg(ChannelReestablish(htlc.channelId, 2, 0, PrivateKey(ByteVector32.Zeroes), bobCurrentPerCommitmentPoint, TlvStream(lastFundingLockedTlvs(bob.commitments))))
      alice2bob.forward(bob, reestablishA)
      bob2alice.forward(alice, reestablishB)
    }

    // alice re-sends the lost revocation
    alice2bob.expectMsg(revA)
    alice2bob.expectNoMessage(100 millis)

    awaitCond(alice.stateName == NORMAL)
    awaitCond(bob.stateName == NORMAL)
  }

  test("resume htlc settlement", Tag(IgnoreChannelUpdates), Tag(ChannelStateTestsTags.OptionSimpleTaproot)) { f =>
    import f._

    // Successfully send a first payment.
    val (r1, htlc1) = addHtlc(15_000_000 msat, bob, alice, bob2alice, alice2bob)
    crossSign(bob, alice, bob2alice, alice2bob)
    fulfillHtlc(htlc1.id, r1, alice, bob, alice2bob, bob2alice)
    crossSign(alice, bob, alice2bob, bob2alice)

    // Send a second payment and disconnect right after the fulfill was signed.
    val (r2, htlc2) = addHtlc(25_000_000 msat, bob, alice, bob2alice, alice2bob)
    crossSign(bob, alice, bob2alice, alice2bob)
    fulfillHtlc(htlc2.id, r2, alice, bob, alice2bob, bob2alice)
    val sender = TestProbe()
    alice ! CMD_SIGN(Some(sender.ref))
    sender.expectMsgType[RES_SUCCESS[CMD_SIGN]]
    alice2bob.expectMsgType[CommitSig]
    alice2bob.forward(bob)
    val revB = bob2alice.expectMsgType[RevokeAndAck]
    val bobCommitSig1 = bob2alice.expectMsgType[CommitSig]
    disconnect(alice, bob)

    reconnect(alice, bob, alice2bob, bob2alice)
    val reestablishA = alice2bob.expectMsgType[ChannelReestablish]
    assert(reestablishA.nextLocalCommitmentNumber == 4)
    assert(reestablishA.nextRemoteRevocationNumber == 3)
    val reestablishB = bob2alice.expectMsgType[ChannelReestablish]
    assert(reestablishB.nextLocalCommitmentNumber == 5)
    assert(reestablishB.nextRemoteRevocationNumber == 3)

    bob2alice.forward(alice, reestablishB)
    // Alice does not re-send messages that Bob already received.
    alice2bob.expectNoMessage(100 millis)

    alice2bob.forward(bob, reestablishA)
    // Bob re-sends its revocation and signature, Alice then completes the update.
    // Note that Bob signs with a fresh nonce instead of retransmitting its previous signature, in case Alice changed her nonce.
    bob2alice.expectMsg(revB)
    bob2alice.forward(alice)
    val bobCommitSig2 = bob2alice.expectMsgType[CommitSig]
    assert(bobCommitSig2.partialSignature_opt.get != bobCommitSig1.partialSignature_opt.get)
    bob2alice.forward(alice)
    alice2bob.expectMsgType[RevokeAndAck]
    alice2bob.forward(bob)

    assert(alice.stateData.asInstanceOf[DATA_NORMAL].commitments.localCommitIndex == 4)
    assert(bob.stateData.asInstanceOf[DATA_NORMAL].commitments.localCommitIndex == 4)
  }

  test("reconnect with an outdated commitment", Tag(IgnoreChannelUpdates)) { f =>
    import f._

    val (ra1, htlca1) = addHtlc(250000000 msat, alice, bob, alice2bob, bob2alice)
    crossSign(alice, bob, alice2bob, bob2alice)
    val (ra2, htlca2) = addHtlc(100000000 msat, alice, bob, alice2bob, bob2alice)
    crossSign(alice, bob, alice2bob, bob2alice)
    val (ra3, htlca3) = addHtlc(10000 msat, alice, bob, alice2bob, bob2alice)
    crossSign(alice, bob, alice2bob, bob2alice)
    val oldStateData = alice.stateData
    fulfillHtlc(htlca1.id, ra1, bob, alice, bob2alice, alice2bob)
    crossSign(bob, alice, bob2alice, alice2bob)
    fulfillHtlc(htlca2.id, ra2, bob, alice, bob2alice, alice2bob)
    crossSign(bob, alice, bob2alice, alice2bob)
    fulfillHtlc(htlca3.id, ra3, bob, alice, bob2alice, alice2bob)
    crossSign(bob, alice, bob2alice, alice2bob)

    // we simulate a disconnection
    disconnect(alice, bob)

    // then we manually replace alice's state with an older one
    alice.setState(OFFLINE, oldStateData)

    // then we reconnect them
    reconnect(alice, bob, alice2bob, bob2alice)

    // peers exchange channel_reestablish messages
    val reestablishA = alice2bob.expectMsgType[ChannelReestablish]
    val reestablishB = bob2alice.expectMsgType[ChannelReestablish]

    // alice then realizes it has an old state...
    bob2alice.forward(alice, reestablishB)
    // ... and ask bob to publish its current commitment
    val error = alice2bob.expectMsgType[Error]
    assert(error == Error(channelId(alice), PleasePublishYourCommitment(channelId(alice)).getMessage))
    alice2bob.forward(bob)

    // alice now waits for bob to publish its commitment
    awaitCond(alice.stateName == WAIT_FOR_REMOTE_PUBLISH_FUTURE_COMMITMENT)

    // bob publishes its commitment when it detects that alice has an outdated commitment
    alice2bob.forward(bob, reestablishA)
    val bobCommitTx = bob2blockchain.expectMsgType[PublishFinalTx].tx
    alice ! WatchFundingSpentTriggered(bobCommitTx)

    // alice is able to claim its main output
    val claimMainOutput = alice2blockchain.expectMsgType[PublishFinalTx].tx
    claimMainOutput.correctlySpends(bobCommitTx :: Nil, ScriptFlags.STANDARD_SCRIPT_VERIFY_FLAGS)
  }

  def reconnectWithOutdatedCommitment(f: FixtureParam): Transaction = {
    import f._

    // we start by storing the current state
    val oldStateData = alice.stateData
    // then we add an htlc and sign it
    addHtlc(250000000 msat, alice, bob, alice2bob, bob2alice)
    alice ! CMD_SIGN()
    alice2bob.expectMsgType[CommitSig]
    alice2bob.forward(bob)
    // alice will receive neither the revocation nor the commit sig
    bob2alice.expectMsgType[RevokeAndAck]
    bob2alice.expectMsgType[CommitSig]

    // we keep track of bob commitment tx for later
    val bobCommitTx = bob.signCommitTx()

    // we simulate a disconnection
    disconnect(alice, bob)

    // then we manually replace alice's state with an older one
    alice.setState(OFFLINE, oldStateData)

    // then we reconnect them
    reconnect(alice, bob, alice2bob, bob2alice)

    val reestablishA = alice2bob.expectMsgType[ChannelReestablish]
    val reestablishB = bob2alice.expectMsgType[ChannelReestablish]

    // bob cannot detect that alice is late (because alice has just missed one state), so it starts normally
    alice2bob.forward(bob, reestablishA)
    bob2alice.expectMsgType[RevokeAndAck]
    bob2alice.expectMsgType[CommitSig]
    bob2alice.expectNoMessage(100 millis)
    bob2blockchain.expectNoMessage(100 millis)

    // bob tells alice that she's let but cannot prove it
    bob2alice.forward(alice, reestablishB)

    // alice force-closes the channel
    val error = alice2bob.expectMsgType[Error]
    assert(error == Error(channelId(alice), ForcedLocalCommit(channelId(alice)).getMessage))
    alice2bob.forward(bob)
    bobCommitTx
  }

  test("reconnect with an outdated commitment (but counterparty can't tell), Alice and Bob publish their commit tx, Alice wins", Tag(IgnoreChannelUpdates)) { f =>
    import f._

    val bobCommitTx = reconnectWithOutdatedCommitment(f)
    awaitCond(alice.stateName == CLOSING)
    val localCommitPublished = alice.stateData.asInstanceOf[DATA_CLOSING].localCommitPublished.get
    alice2blockchain.expectFinalTxPublished(localCommitPublished.commitTx.txid)
    val anchorTx = alice2blockchain.expectReplaceableTxPublished[ClaimLocalAnchorTx]
    val mainDelayedTx = alice2blockchain.expectFinalTxPublished("local-main-delayed")
    mainDelayedTx.tx.correctlySpends(localCommitPublished.commitTx :: Nil, ScriptFlags.STANDARD_SCRIPT_VERIFY_FLAGS)
    alice2blockchain.expectWatchTxConfirmed(localCommitPublished.commitTx.txid)
    alice2blockchain.expectWatchOutputsSpent(Seq(mainDelayedTx.input, anchorTx.input.outPoint))
    alice2blockchain.expectNoMessage(100 millis)

    // alice is still able to spent bob's commitment if he decides to publish it anyway
    alice ! WatchFundingSpentTriggered(bobCommitTx)
    val claimMainOutput = alice2blockchain.expectMsgType[PublishFinalTx].tx
    claimMainOutput.correctlySpends(bobCommitTx :: Nil, ScriptFlags.STANDARD_SCRIPT_VERIFY_FLAGS)

    // alice wins the race
    alice ! WatchTxConfirmedTriggered(BlockHeight(0), 0, localCommitPublished.commitTx)
    alice ! WatchTxConfirmedTriggered(BlockHeight(0), 0, mainDelayedTx.tx)

    awaitCond(alice.stateName == CLOSED)
  }

  test("reconnect with an outdated commitment (but counterparty can't tell), Alice and Bob publish their commit tx, Bob wins", Tag(IgnoreChannelUpdates)) { f =>
    import f._

    val bobCommitTx = reconnectWithOutdatedCommitment(f)
    awaitCond(alice.stateName == CLOSING)
    val localCommitPublished = alice.stateData.asInstanceOf[DATA_CLOSING].localCommitPublished.get
    alice2blockchain.expectFinalTxPublished(localCommitPublished.commitTx.txid)
    val anchorTx = alice2blockchain.expectReplaceableTxPublished[ClaimLocalAnchorTx]
    val mainDelayedTx = alice2blockchain.expectFinalTxPublished("local-main-delayed")
    mainDelayedTx.tx.correctlySpends(localCommitPublished.commitTx :: Nil, ScriptFlags.STANDARD_SCRIPT_VERIFY_FLAGS)
    alice2blockchain.expectWatchTxConfirmed(localCommitPublished.commitTx.txid)
    alice2blockchain.expectWatchOutputsSpent(Seq(mainDelayedTx.input, anchorTx.input.outPoint))
    alice2blockchain.expectNoMessage(100 millis)

    // alice is still able to spent bob's commitment if he decides to publish it anyway
    alice ! WatchFundingSpentTriggered(bobCommitTx)
    val claimMainOutput = alice2blockchain.expectMsgType[PublishFinalTx].tx
    claimMainOutput.correctlySpends(bobCommitTx :: Nil, ScriptFlags.STANDARD_SCRIPT_VERIFY_FLAGS)

    // bob wins the race
    alice ! WatchTxConfirmedTriggered(BlockHeight(0), 0, bobCommitTx)
    alice ! WatchTxConfirmedTriggered(BlockHeight(0), 0, claimMainOutput)

    awaitCond(alice.stateName == CLOSED)
  }

  test("counterparty lies about having a more recent commitment and publishes current commitment", Tag(IgnoreChannelUpdates)) { f =>
    import f._

    // the current state contains a pending htlc
    addHtlc(250_000_000 msat, alice, bob, alice2bob, bob2alice)
    crossSign(alice, bob, alice2bob, bob2alice)
    val bobCommitTx = bob.signCommitTx()

    // we simulate a disconnection followed by a reconnection
    disconnect(alice, bob)
    reconnect(alice, bob, alice2bob, bob2alice)
    // bob sends an invalid channel_reestablish
    alice2bob.expectMsgType[ChannelReestablish]
    val invalidReestablish = bob2alice.expectMsgType[ChannelReestablish].copy(nextRemoteRevocationNumber = 42)
    bob2alice.send(alice, invalidReestablish)

    // Alice sees that claim and force-closes the channel
    awaitCond(alice.stateName == CLOSING)
    val localCommitPublished = alice.stateData.asInstanceOf[DATA_CLOSING].localCommitPublished.get
    alice2blockchain.expectFinalTxPublished(localCommitPublished.commitTx.txid)
    val anchorTx = alice2blockchain.expectReplaceableTxPublished[ClaimLocalAnchorTx]
    val mainDelayedTx = alice2blockchain.expectFinalTxPublished("local-main-delayed")
    val htlcTimeoutTx = alice2blockchain.expectReplaceableTxPublished[HtlcTimeoutTx]
    mainDelayedTx.tx.correctlySpends(localCommitPublished.commitTx :: Nil, ScriptFlags.STANDARD_SCRIPT_VERIFY_FLAGS)
    alice2blockchain.expectWatchTxConfirmed(localCommitPublished.commitTx.txid)
    alice2blockchain.expectWatchOutputsSpent(Seq(mainDelayedTx.input, anchorTx.input.outPoint, htlcTimeoutTx.input.outPoint))
    alice2blockchain.expectNoMessage(100 millis)

    // bob publishes the latest commitment
    alice ! WatchFundingSpentTriggered(bobCommitTx)

    // alice is able to claim her main output and the htlc (once it times out)
    alice2blockchain.expectReplaceableTxPublished[ClaimRemoteAnchorTx]
    val claimMainOutput = alice2blockchain.expectMsgType[PublishFinalTx].tx
    claimMainOutput.correctlySpends(bobCommitTx :: Nil, ScriptFlags.STANDARD_SCRIPT_VERIFY_FLAGS)
    val claimHtlc = alice2blockchain.expectReplaceableTxPublished[ClaimHtlcTimeoutTx]
    claimHtlc.sign().correctlySpends(bobCommitTx :: Nil, ScriptFlags.STANDARD_SCRIPT_VERIFY_FLAGS)
  }

  test("counterparty lies about having a more recent commitment and publishes revoked commitment", Tag(IgnoreChannelUpdates)) { f =>
    import f._

    // we sign a new commitment to make sure the first one is revoked
    val bobRevokedCommitTx = bob.signCommitTx()
    addHtlc(250_000_000 msat, alice, bob, alice2bob, bob2alice)
    crossSign(alice, bob, alice2bob, bob2alice)

    // we simulate a disconnection followed by a reconnection
    disconnect(alice, bob)
    reconnect(alice, bob, alice2bob, bob2alice)
    // bob sends an invalid channel_reestablish
    alice2bob.expectMsgType[ChannelReestablish]
    val invalidReestablish = bob2alice.expectMsgType[ChannelReestablish].copy(nextLocalCommitmentNumber = 42)
    bob2alice.send(alice, invalidReestablish)

    // Alice sees that claim and force-closes the channel
    awaitCond(alice.stateName == CLOSING)
    val localCommitPublished = alice.stateData.asInstanceOf[DATA_CLOSING].localCommitPublished.get
    alice2blockchain.expectFinalTxPublished(localCommitPublished.commitTx.txid)
    val anchorTx = alice2blockchain.expectReplaceableTxPublished[ClaimLocalAnchorTx]
    val mainDelayedTx = alice2blockchain.expectFinalTxPublished("local-main-delayed")
    mainDelayedTx.tx.correctlySpends(localCommitPublished.commitTx :: Nil, ScriptFlags.STANDARD_SCRIPT_VERIFY_FLAGS)
    val htlcTimeoutTx = alice2blockchain.expectReplaceableTxPublished[HtlcTimeoutTx]
    alice2blockchain.expectWatchTxConfirmed(localCommitPublished.commitTx.txid)
    alice2blockchain.expectWatchOutputsSpent(Seq(mainDelayedTx.input, anchorTx.input.outPoint, htlcTimeoutTx.input.outPoint))
    alice2blockchain.expectNoMessage(100 millis)

    // bob publishes the revoked commitment
    alice ! WatchFundingSpentTriggered(bobRevokedCommitTx)

    // alice is able to claim all outputs
    assert(bobRevokedCommitTx.txOut.length == 4)
    val claimMainOutput = alice2blockchain.expectMsgType[PublishFinalTx].tx
    claimMainOutput.correctlySpends(bobRevokedCommitTx :: Nil, ScriptFlags.STANDARD_SCRIPT_VERIFY_FLAGS)
    val claimRevokedOutput = alice2blockchain.expectMsgType[PublishFinalTx].tx
    claimRevokedOutput.correctlySpends(bobRevokedCommitTx :: Nil, ScriptFlags.STANDARD_SCRIPT_VERIFY_FLAGS)
    assert(claimRevokedOutput.txIn.head.outPoint.index != claimMainOutput.txIn.head.outPoint.index)
  }

  /**
   * Attacker controls both A and C in A -> V -> C, victim V is Bob here (Alice plays A).
   * V holds an incoming HTLC from A and has learned the preimage downstream from C.
   * V must force-close A-V before the HTLC expires, otherwise A can sweep it via the timeout path.
   */
  test("counterparty lies about peer being late to try and steal HTLCs", Tag(IgnoreChannelUpdates)) { f =>
    import f._

    // A offers an HTLC to V and it is cross-signed: V now holds an incoming HTLC.
    val (r, htlc) = addHtlc(50_000_000 msat, alice, bob, alice2bob, bob2alice)
    crossSign(alice, bob, alice2bob, bob2alice)
    val channelId = bob.stateData.asInstanceOf[DATA_NORMAL].channelId
    val victimCommitTx = bob.signCommitTx()

    // C settles downstream, so V learns the preimage: the relayer records the fulfill command.
    bob.underlyingActor.nodeParams.db.pendingCommands.addSettlementCommand(channelId, CMD_FULFILL_HTLC(htlc.id, r, None, None, commit = true))

    val listener = TestProbe()
    bob.underlying.system.eventStream.subscribe(listener.ref, classOf[ChannelErrorOccurred])

    // A disconnects before the fulfill is cross-signed, then poisons the channel on reconnection.
    disconnect(alice, bob)
    reconnect(alice, bob, alice2bob, bob2alice)
    val honest = alice2bob.expectMsgType[ChannelReestablish]
    bob2alice.expectMsgType[ChannelReestablish]
    val remoteCommitIndex = bob.stateData.asInstanceOf[DATA_NORMAL].commitments.remoteCommitIndex
    val localCommitIndex = bob.stateData.asInstanceOf[DATA_NORMAL].commitments.localCommitIndex

    // next_remote_revocation_number is honest, so step 1 of checkSync passes; only next_local_commitment_number lies.
    val poisoned = honest.copy(nextLocalCommitmentNumber = remoteCommitIndex + 2)
    assert(poisoned.nextRemoteRevocationNumber == localCommitIndex)
    alice2bob.send(bob, poisoned)

    // alice claims that bob is late but does not prove it: bob force-closes the channel
    assert(bob2alice.expectMsgType[Error] == Error(channelId, ForcedLocalCommit(channelId).getMessage))
    awaitCond(bob.stateName == CLOSING)

    val localCommitPublished = bob.stateData.asInstanceOf[DATA_CLOSING].localCommitPublished.get
    bob2blockchain.expectFinalTxPublished(localCommitPublished.commitTx.txid)
    val anchorTx = bob2blockchain.expectReplaceableTxPublished[ClaimLocalAnchorTx]
    val mainDelayedTx = bob2blockchain.expectFinalTxPublished("local-main-delayed")
    mainDelayedTx.tx.correctlySpends(localCommitPublished.commitTx :: Nil, ScriptFlags.STANDARD_SCRIPT_VERIFY_FLAGS)
    bob2blockchain.expectWatchTxConfirmed(localCommitPublished.commitTx.txid)
    bob2blockchain.expectWatchOutputsSpent(Seq(mainDelayedTx.input, anchorTx.input.outPoint))
    bob2blockchain.expectMsgType[WatchOutputSpent]
    bob2blockchain.expectReplaceableTxPublished[HtlcSuccessTx]
  }

  test("change relay fee while offline", Tag(IgnoreChannelUpdates)) { f =>
    import f._
    val sender = TestProbe()

    // we simulate a disconnection
    disconnect(alice, bob)

    // alice and bob will not announce that their channel is OFFLINE
    channelUpdateListener.expectNoMessage(300 millis)

    // we make alice update here relay fee
    alice ! CMD_UPDATE_RELAY_FEE(sender.ref, 4200 msat, 123456)
    sender.expectMsgType[RES_SUCCESS[CMD_UPDATE_RELAY_FEE]]

    // alice doesn't broadcast the new channel_update yet
    channelUpdateListener.expectNoMessage(300 millis)

    // then we reconnect them
    reconnect(alice, bob, alice2bob, bob2alice)

    // peers exchange channel_reestablish messages
    alice2bob.expectMsgType[ChannelReestablish]
    bob2alice.expectMsgType[ChannelReestablish]
    // note that we don't forward the channel_reestablish so that only alice reaches NORMAL state, it facilitates the test below
    bob2alice.forward(alice)

    // then alice reaches NORMAL state, and after a delay she broadcasts the channel_update
    val channelUpdate = channelUpdateListener.expectMsgType[LocalChannelUpdate](20 seconds).channelUpdate
    assert(channelUpdate.feeBaseMsat == 4200.msat)
    assert(channelUpdate.feeProportionalMillionths == 123456)
    assert(channelUpdate.channelFlags.isEnabled)

    // no more messages
    channelUpdateListener.expectNoMessage(300 millis)
  }

  test("broadcast disabled channel_update while offline") { f =>
    import f._
    val sender = TestProbe()

    // we simulate a disconnection
    disconnect(alice, bob)

    // alice and bob will not announce that their channel is OFFLINE
    channelUpdateListener.expectNoMessage(300 millis)

    // we attempt to send a payment
    alice ! CMD_ADD_HTLC(sender.ref, 4200 msat, randomBytes32(), CltvExpiry(123456), TestConstants.emptyOnionPacket, None, Reputation.Score.max(accountable = false), None, localOrigin(sender.ref))
    sender.expectMsgType[RES_ADD_FAILED[ChannelUnavailable]]

    // alice will broadcast a new disabled channel_update
    val update = channelUpdateListener.expectMsgType[LocalChannelUpdate]
    assert(!update.channelUpdate.channelFlags.isEnabled)
  }

  test("replay pending commands when going back to NORMAL", Tag(IgnoreChannelUpdates)) { f =>
    import f._
    val (r, htlc) = addHtlc(50000000 msat, alice, bob, alice2bob, bob2alice)
    crossSign(alice, bob, alice2bob, bob2alice)
    val initialState = bob.stateData.asInstanceOf[DATA_NORMAL]
    disconnect(alice, bob)

    // We simulate a pending fulfill
    bob.underlyingActor.nodeParams.db.pendingCommands.addSettlementCommand(initialState.channelId, CMD_FULFILL_HTLC(htlc.id, r, None, None, commit = true))

    // then we reconnect them
    reconnect(alice, bob, alice2bob, bob2alice)

    // peers exchange channel_reestablish messages
    alice2bob.expectMsgType[ChannelReestablish]
    bob2alice.expectMsgType[ChannelReestablish]
    alice2bob.forward(bob)
    bob2alice.forward(alice)

    bob2alice.expectMsgType[UpdateFulfillHtlc]
  }

  test("replay pending commands when going back to SHUTDOWN") { f =>
    import f._
    val sender = TestProbe()
    val (r, htlc) = addHtlc(50000000 msat, alice, bob, alice2bob, bob2alice)
    crossSign(alice, bob, alice2bob, bob2alice)
    val initialState = bob.stateData.asInstanceOf[DATA_NORMAL]

    // We initiate a mutual close
    alice ! CMD_CLOSE(sender.ref, None, None)
    alice2bob.expectMsgType[Shutdown]
    alice2bob.forward(bob)
    bob2alice.expectMsgType[Shutdown]
    bob2alice.forward(alice)

    disconnect(alice, bob)

    // We simulate a pending fulfill
    bob.underlyingActor.nodeParams.db.pendingCommands.addSettlementCommand(initialState.channelId, CMD_FULFILL_HTLC(htlc.id, r, None, None, commit = true))

    // then we reconnect them
    reconnect(alice, bob, alice2bob, bob2alice)

    // peers exchange channel_reestablish messages
    alice2bob.expectMsgType[ChannelReestablish]
    bob2alice.expectMsgType[ChannelReestablish]
    alice2bob.forward(bob)
    bob2alice.forward(alice)

    // peers re-exchange shutdown messages
    alice2bob.expectMsgType[Shutdown]
    bob2alice.expectMsgType[Shutdown]
    alice2bob.forward(bob)
    bob2alice.forward(alice)

    bob2alice.expectMsgType[UpdateFulfillHtlc]
    bob2alice.expectMsgType[CommitSig]
  }

  test("pending non-relayed fulfill htlcs will timeout upstream") { f =>
    import f._
    val (r, htlc) = addHtlc(50_000_000 msat, alice, bob, alice2bob, bob2alice)
    crossSign(alice, bob, alice2bob, bob2alice)

    val listener = TestProbe()
    bob.underlying.system.eventStream.subscribe(listener.ref, classOf[ChannelErrorOccurred])

    val initialState = bob.stateData.asInstanceOf[DATA_NORMAL]
    val initialCommitTx = bob.signCommitTx()
    val htlcSuccessTx = bob.htlcTxs().head
    assert(htlcSuccessTx.isInstanceOf[UnsignedHtlcSuccessTx])

    disconnect(alice, bob)

    // We simulate a pending fulfill on that HTLC but not relayed.
    // When it is close to expiring upstream, we should close the channel.
    bob.underlyingActor.nodeParams.db.pendingCommands.addSettlementCommand(initialState.channelId, CMD_FULFILL_HTLC(htlc.id, r, None, None, commit = true))
    bob ! CurrentBlockHeight(htlc.cltvExpiry.blockHeight - bob.underlyingActor.nodeParams.channelConf.fulfillSafetyBeforeTimeout.toInt)

    val ChannelErrorOccurred(_, _, _, LocalError(err), isFatal) = listener.expectMsgType[ChannelErrorOccurred]
    assert(isFatal)
    assert(err.isInstanceOf[HtlcsWillTimeoutUpstream])

    bob2blockchain.expectFinalTxPublished(initialCommitTx.txid)
    val anchorTx = bob2blockchain.expectReplaceableTxPublished[ClaimLocalAnchorTx]
    val mainDelayedTx = bob2blockchain.expectFinalTxPublished("local-main-delayed")
    bob2blockchain.expectWatchTxConfirmed(initialCommitTx.txid)
    bob2blockchain.expectWatchOutputsSpent(Seq(mainDelayedTx.input, anchorTx.input.outPoint, htlcSuccessTx.input.outPoint))
    assert(bob2blockchain.expectReplaceableTxPublished[HtlcSuccessTx].input == htlcSuccessTx.input)
    bob2blockchain.expectNoMessage(100 millis)
  }

  test("pending non-relayed fail htlcs will timeout upstream") { f =>
    import f._
    val (_, htlc) = addHtlc(50_000_000 msat, alice, bob, alice2bob, bob2alice)
    crossSign(alice, bob, alice2bob, bob2alice)

    disconnect(alice, bob)

    // We simulate a pending failure on that HTLC.
    // Even if we get close to expiring upstream we shouldn't close the channel, because we have nothing to lose.
    bob ! CMD_FAIL_HTLC(htlc.id, FailureReason.LocalFailure(IncorrectOrUnknownPaymentDetails(0 msat, BlockHeight(0))), None)
    bob ! CurrentBlockHeight(htlc.cltvExpiry.blockHeight - bob.underlyingActor.nodeParams.channelConf.fulfillSafetyBeforeTimeout.toInt)
    bob2blockchain.expectNoMessage(100 millis)
    alice2blockchain.expectNoMessage(100 millis)
  }

  test("handle feerate changes while offline without HTLCs (funder scenario)") { f =>
    testHandleFeerateFunder(f)
  }

  def testHandleFeerateFunder(f: FixtureParam): Unit = {
    import f._

    // we simulate a disconnection
    disconnect(alice, bob)

    val aliceCommitTx = alice.signCommitTx()
    val currentFeerate = alice.stateData.asInstanceOf[DATA_NORMAL].commitments.latest.localCommit.spec.commitTxFeerate
    // we receive a feerate update that makes our current feerate too low compared to the network's (we multiply by 1.1
    // to ensure the network's feerate is 10% above our threshold).
    val networkFeerate = currentFeerate * (1.1 / alice.underlyingActor.nodeParams.onChainFeeConf.feerateToleranceFor(Bob.nodeParams.nodeId).ratioLow)
    val networkFeerates = FeeratesPerKw.single(networkFeerate)

    // alice is funder
    alice.setBitcoinCoreFeerates(networkFeerates)
    alice ! CurrentFeerates.BitcoinCore(networkFeerates)
    alice2blockchain.expectNoMessage(100 millis)
  }

  test("handle feerate changes while offline (don't close on mismatch)", Tag(DisableOfflineMismatch)) { f =>
    import f._

    // we only close channels on feerate mismatch if there are HTLCs at risk in the commitment
    addHtlc(125000000 msat, alice, bob, alice2bob, bob2alice)
    crossSign(alice, bob, alice2bob, bob2alice)

    // we simulate a disconnection
    disconnect(alice, bob)

    val aliceStateData = alice.stateData.asInstanceOf[DATA_NORMAL]
    val currentFeeratePerKw = aliceStateData.commitments.latest.localCommit.spec.commitTxFeerate
    // we receive a feerate update that makes our current feerate too low compared to the network's (we multiply by 1.1
    // to ensure the network's feerate is 10% above our threshold).
    val networkFeeratePerKw = currentFeeratePerKw * (1.1 / alice.underlyingActor.nodeParams.onChainFeeConf.feerateToleranceFor(Bob.nodeParams.nodeId).ratioLow)
    val networkFeerates = FeeratesPerKw.single(networkFeeratePerKw)

    // this time Alice will ignore feerate changes for the offline channel
    alice.setBitcoinCoreFeerates(networkFeerates)
    alice ! CurrentFeerates.BitcoinCore(networkFeerates)
    alice2blockchain.expectNoMessage(100 millis)
    alice2bob.expectNoMessage(100 millis)
  }

  test("re-send announcement_signatures on reconnection", Tag(ChannelStateTestsTags.ChannelsPublic), Tag(ChannelStateTestsTags.DoNotInterceptGossip)) { f =>
    import f._

    // Alice receives Bob's announcement_signatures, but Bob doesn't receive Alice's.
    bob2alice.expectMsgType[AnnouncementSignatures]
    bob2alice.forward(alice)
    bob2alice.expectMsgType[ChannelUpdate]
    alice2bob.expectMsgType[AnnouncementSignatures]
    alice2bob.expectMsgType[ChannelUpdate]

    // We simulate a disconnection / reconnection.
    disconnect(alice, bob)
    reconnect(alice, bob, alice2bob, bob2alice)

    // Alice and Bob exchange channel_reestablish and channel_ready again.
    assert(!alice2bob.expectMsgType[ChannelReestablish].retransmitAnnSigs)
    assert(bob2alice.expectMsgType[ChannelReestablish].retransmitAnnSigs)
    bob2alice.forward(alice)
    alice2bob.forward(bob)
    alice2bob.expectMsgType[ChannelReady]
    alice2bob.forward(bob)
    bob2alice.expectMsgType[ChannelReady]
    bob2alice.forward(alice)

    // Alice retransmits announcement_signatures because Bob requested it.
    val annSigsAlice = alice2bob.expectMsgType[AnnouncementSignatures]
    alice2bob.forward(bob)
    alice2bob.expectNoMessage(100 millis)

    // Bob retransmits announcement_signatures because he hasn't received Alice's announcement_signatures.
    val annSigsBob = bob2alice.expectMsgType[AnnouncementSignatures]
    bob2alice.forward(alice, annSigsBob)
    // Alice and Bob ignore redundant announcement_signatures.
    alice2bob.forward(bob, annSigsAlice)
    bob2alice.expectNoMessage(100 millis)
    bob2alice.forward(alice, annSigsBob)
    alice2bob.expectNoMessage(100 millis)
  }

  test("receive many announcement_signatures before channel_reestablish") { f =>
    import f._

    disconnect(alice, bob)
    reconnect(alice, bob, alice2bob, bob2alice)
    alice2bob.expectMsgType[ChannelReestablish]
    bob2alice.expectMsgType[ChannelReestablish]
    awaitCond(alice.stateName == SYNCING)

    // Bob sends many announcement_signatures before channel_reestablish: Alice delays them.
    val annSigs = (0 until 10).map(_ => AnnouncementSignatures(channelId(alice), RealShortChannelId(BlockHeight(400_000), 42, 0), randomBytes64(), randomBytes64()))
    annSigs.foreach(a => alice ! a)
    annSigs.foreach(_ => alice2bob.expectMsgType[fr.acinq.eclair.wire.protocol.Warning])
    assert(alice.isTimerActive(Channel.EarlyAnnouncementSignaturesTimer))
    // Alice only keeps the last one, otherwise Bob could make her keep an unbounded number of them.
    alice2bob.expectMsgType[fr.acinq.eclair.wire.protocol.Warning](10 seconds)
    alice2bob.expectNoMessage(1 second)
  }

  test("re-send channel_update on reconnection for unannounced channels") { f =>
    import f._

    // we simulate a disconnection / reconnection
    disconnect(alice, bob)
    // we wait 1s so the new channel_update doesn't have the same timestamp
    TestUtils.waitFor(1 second)
    reconnect(alice, bob, alice2bob, bob2alice)
    alice2bob.expectMsgType[ChannelReestablish]
    bob2alice.expectMsgType[ChannelReestablish]
    bob2alice.forward(alice)
    alice2bob.forward(bob)
    alice2bob.expectMsgType[ChannelReady]
    bob2alice.expectMsgType[ChannelReady]

    // alice and bob resend their channel update at reconnection (unannounced channel)
    alice2bob.expectMsgType[ChannelUpdate]
    bob2alice.expectMsgType[ChannelUpdate]
    alice2bob.expectNoMessage(100 millis)
    bob2alice.expectNoMessage(100 millis)

    // we make the peers exchange a few messages
    addHtlc(250000000 msat, alice, bob, alice2bob, bob2alice)
    crossSign(alice, bob, alice2bob, bob2alice)

    // we simulate a disconnection / reconnection
    disconnect(alice, bob)
    // we wait 1s so the new channel_update doesn't have the same timestamp
    TestUtils.waitFor(1 second)
    reconnect(alice, bob, alice2bob, bob2alice)
    alice2bob.expectMsgType[ChannelReestablish]
    bob2alice.expectMsgType[ChannelReestablish]
    bob2alice.forward(alice)
    alice2bob.forward(bob)

    // alice and bob resend their channel update at reconnection (unannounced channel)
    alice2bob.expectMsgType[ChannelUpdate]
    bob2alice.expectMsgType[ChannelUpdate]
    alice2bob.expectNoMessage(100 millis)
    bob2alice.expectNoMessage(100 millis)

    // we get disconnected again
    disconnect(alice, bob)
    // we wait 1s so the new channel_update doesn't have the same timestamp
    TestUtils.waitFor(1 second)
    reconnect(alice, bob, alice2bob, bob2alice)
    alice2bob.expectMsgType[ChannelReestablish]
    bob2alice.expectMsgType[ChannelReestablish]
    bob2alice.forward(alice)
    alice2bob.forward(bob)

    // this time peers re-send their channel_update
    alice2bob.expectMsgType[ChannelUpdate]
    bob2alice.expectMsgType[ChannelUpdate]
    // and the channel is enabled
    channelUpdateListener.expectMsgType[LocalChannelUpdate]
  }

  test("recv WatchFundingSpentTriggered (unrecognized commit)") { f =>
    import f._
    alice ! WatchFundingSpentTriggered(Transaction(0, Nil, Nil, 0))
    alice2blockchain.expectNoMessage(100 millis)
    assert(alice.stateName == NORMAL)
  }

  def disconnect(alice: TestFSMRef[ChannelState, ChannelData, Channel], bob: TestFSMRef[ChannelState, ChannelData, Channel]): Unit = {
    alice ! INPUT_DISCONNECTED
    bob ! INPUT_DISCONNECTED
    awaitCond(alice.stateName == OFFLINE)
    awaitCond(bob.stateName == OFFLINE)
  }

  def reconnect(alice: TestFSMRef[ChannelState, ChannelData, Channel], bob: TestFSMRef[ChannelState, ChannelData, Channel], alice2bob: TestProbe, bob2alice: TestProbe): (PublicKey, PublicKey) = {
    val aliceInit = Init(alice.nodeParams.initFeaturesFor(bob.nodeParams.nodeId))
    val bobInit = Init(bob.nodeParams.initFeaturesFor(alice.nodeParams.nodeId))

    alice ! INPUT_RECONNECTED(alice2bob.ref, aliceInit, bobInit)
    bob ! INPUT_RECONNECTED(bob2alice.ref, bobInit, aliceInit)

    val aliceCommitments = alice.stateData.asInstanceOf[ChannelDataWithCommitments].commitments
    val aliceCurrentPerCommitmentPoint = alice.underlyingActor.channelKeys.commitmentPoint(aliceCommitments.localCommitIndex)

    val bobCommitments = bob.stateData.asInstanceOf[ChannelDataWithCommitments].commitments
    val bobCurrentPerCommitmentPoint = bob.underlyingActor.channelKeys.commitmentPoint(bobCommitments.localCommitIndex)

    (aliceCurrentPerCommitmentPoint, bobCurrentPerCommitmentPoint)
  }

  test("re-send channel_ready when peer expects pre-splice behavior", Tag(ChannelStateTestsTags.DisableSplice), Tag(IgnoreChannelUpdates)) { f =>
    import f._

    // we simulate a disconnection / reconnection
    disconnect(alice, bob)
    reconnect(alice, bob, alice2bob, bob2alice)
    alice2bob.expectMsgType[ChannelReestablish]
    bob2alice.expectMsgType[ChannelReestablish]
    bob2alice.forward(alice)
    alice2bob.forward(bob)

    // Alice will resend her channel_ready on reconnection because the channel hasn't been used for any payment yet (pre-splice behavior).
    alice2bob.expectMsgType[ChannelReady]
    bob2alice.expectMsgType[ChannelReady]
    alice2bob.expectNoMessage(100 millis)

    // we update the channel
    addHtlc(50000000 msat, alice, bob, alice2bob, bob2alice)
    crossSign(alice, bob, alice2bob, bob2alice)

    // we simulate a disconnection / reconnection
    disconnect(alice, bob)
    reconnect(alice, bob, alice2bob, bob2alice)
    alice2bob.expectMsgType[ChannelReestablish]
    bob2alice.expectMsgType[ChannelReestablish]
    bob2alice.forward(alice)
    alice2bob.forward(bob)

    // Alice will NOT resend her channel_ready on reconnection because the channel has been used for a payment (pre-splice behavior).
    alice2bob.expectNoMessage(100 millis)
  }

  test("re-send announcement_signatures when peer expects pre-splice behavior", Tag(ChannelStateTestsTags.ChannelsPublic), Tag(ChannelStateTestsTags.DisableSplice), Tag(IgnoreChannelUpdates)) { f =>
    import f._

    // we simulate a disconnection / reconnection
    disconnect(alice, bob)
    reconnect(alice, bob, alice2bob, bob2alice)
    alice2bob.expectMsgType[ChannelReestablish]
    bob2alice.expectMsgType[ChannelReestablish]
    bob2alice.forward(alice)
    alice2bob.forward(bob)

    // Alice will resend her channel_ready and announcement_signatures at reconnection because she has not received
    // announcement_signatures from bob (pre-splice behavior).
    alice2bob.expectMsgType[ChannelReady]
    alice2bob.expectMsgType[AnnouncementSignatures]
    alice2bob.expectNoMessage(100 millis)
    bob2alice.expectMsgType[ChannelReady]
    bob2alice.expectMsgType[AnnouncementSignatures]
    bob2alice.expectNoMessage(100 millis)

    // we update the channel
    addHtlc(50000000 msat, alice, bob, alice2bob, bob2alice)
    crossSign(alice, bob, alice2bob, bob2alice)

    // we simulate a disconnection / reconnection
    disconnect(alice, bob)
    reconnect(alice, bob, alice2bob, bob2alice)
    alice2bob.expectMsgType[ChannelReestablish]
    bob2alice.expectMsgType[ChannelReestablish]
    bob2alice.forward(alice)
    alice2bob.forward(bob)

    // Alice will resend her channel_ready and announcement_signatures on reconnection, even though the channel has already been used, because
    // she still has not received announcement_signatures from bob (pre-splice behavior).
    alice2bob.expectMsgType[ChannelReady]
    alice2bob.forward(bob)
    alice2bob.expectMsgType[AnnouncementSignatures]
    alice2bob.forward(bob)
    alice2bob.expectNoMessage(100 millis)
    bob2alice.expectMsgType[ChannelReady]
    bob2alice.forward(alice)
    bob2alice.expectMsgType[AnnouncementSignatures]
    bob2alice.forward(alice)
    bob2alice.expectNoMessage(100 millis)

    // we simulate a disconnection / reconnection
    disconnect(alice, bob)
    reconnect(alice, bob, alice2bob, bob2alice)
    alice2bob.expectMsgType[ChannelReestablish]
    bob2alice.expectMsgType[ChannelReestablish]
    bob2alice.forward(alice)
    alice2bob.forward(bob)

    // Alice will NOT resend their channel_ready at reconnection because she has received bob's announcement_signatures (pre-splice behavior).
    alice2bob.expectNoMessage(100 millis)
    bob2alice.expectNoMessage(100 millis)
  }

}
