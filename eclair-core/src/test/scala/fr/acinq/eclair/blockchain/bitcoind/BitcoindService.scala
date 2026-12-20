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

package fr.acinq.eclair.blockchain.bitcoind

import akka.actor.{Actor, ActorRef, ActorSystem, Props}
import akka.pattern.pipe
import akka.testkit.{TestKitBase, TestProbe}
import fr.acinq.bitcoin.psbt.Psbt
import fr.acinq.bitcoin.scalacompat.Crypto.PrivateKey
import fr.acinq.bitcoin.scalacompat.{Block, Btc, BtcAmount, MilliBtc, MnemonicCode, Satoshi, Transaction, TxOut, addressToPublicKeyScript, computeP2WpkhAddress}
import fr.acinq.eclair.blockchain.bitcoind.rpc.BitcoinJsonRPCAuthMethod.{SafeCookie, UserPassword}
import fr.acinq.eclair.blockchain.bitcoind.rpc.{BasicBitcoinJsonRPCClient, BitcoinCoreClient, BitcoinJsonRPCAuthMethod, BitcoinJsonRPCClient}
import fr.acinq.eclair.blockchain.fee.FeeratePerByte
import fr.acinq.eclair.crypto.keymanager.{LocalOnChainKeyManager, OnChainKeyManager}
import fr.acinq.eclair.integration.IntegrationSpec
import fr.acinq.eclair.{BlockHeight, TestUtils, TimestampSecond, randomKey}
import grizzled.slf4j.Logging
import org.json4s.JsonAST._
import sttp.client3.okhttp.OkHttpFutureBackend

import java.io.File
import java.nio.file.Files
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future
import scala.concurrent.duration._
import scala.io.Source
import scala.util.{Success, Try}

trait BitcoindService extends Logging {
  self: TestKitBase =>

  def useEclairSigner: Boolean = false

  import BitcoindService._

  import scala.sys.process._

  implicit val system: ActorSystem
  implicit val sttpBackend: sttp.client3.SttpBackend[Future, sttp.capabilities.WebSockets] = OkHttpFutureBackend()

  val defaultWallet: String = if (useEclairSigner) "eclair" else "miner"
  val bitcoindPort: Int = TestUtils.availablePort
  val bitcoindRpcPort: Int = TestUtils.availablePort
  val bitcoindZmqBlockPort: Int = TestUtils.availablePort
  val bitcoindZmqTxPort: Int = TestUtils.availablePort

  val INTEGRATION_TMP_DIR: File = TestUtils.newIntegrationTmpDir()
  logger.info(s"using tmp dir: $INTEGRATION_TMP_DIR")

  val PATH_BITCOIND = sys.env.get("BITCOIND_DIR") match {
    case Some(customBitcoinDir) => new File(customBitcoinDir, "bitcoind")
    case None => new File(TestUtils.BUILD_DIRECTORY, "bitcoin-32.1/bin/bitcoind")
  }
  logger.info(s"using bitcoind: $PATH_BITCOIND")
  val PATH_BITCOIND_DATADIR = new File(INTEGRATION_TMP_DIR, "datadir-bitcoin")

  var bitcoind: Process = _
  var bitcoinrpcclient: BitcoinJsonRPCClient = _
  var bitcoinrpcauthmethod: BitcoinJsonRPCAuthMethod = _
  var bitcoincli: ActorRef = _
  val mnemonics = "legal winner thank year wave sausage worth useful legal winner thank year wave sausage worth useful legal winner thank year wave sausage worth title"
  val passphrase = ""
  val eclairSignerConf =
    s"""
       |{
       |    eclair {
       |        signer {
       |            wallet = "eclair"
       |            mnemonics = $mnemonics
       |            passphrase = "$passphrase"
       |            timestamp = ${TimestampSecond.now().toLong}
       |        }
       |    }
       |}
       |""".stripMargin
  val onChainKeyManager = new LocalOnChainKeyManager("eclair", MnemonicCode.toSeed(mnemonics, passphrase), TimestampSecond.now(), Block.RegtestGenesisBlock.hash)

  def startBitcoind(useCookie: Boolean = false,
                    defaultAddressType_opt: Option[String] = Some("bech32m"),
                    changeAddressType_opt: Option[String] = Some("bech32m"),
                    mempoolSize_opt: Option[Int] = None, // mempool size in MB
                    mempoolMinFeerate_opt: Option[FeeratePerByte] = None, // transactions below this feerate won't be accepted in the mempool
                    startupFlags: String = ""): Unit = {
    Files.createDirectories(PATH_BITCOIND_DATADIR.toPath)
    if (!Files.exists(new File(PATH_BITCOIND_DATADIR.toString, "bitcoin.conf").toPath)) {
      val is = classOf[IntegrationSpec].getResourceAsStream("/integration/bitcoin.conf")
      val conf = {
        val defaultConf = Source.fromInputStream(is).mkString
          .replace("<port>", bitcoindPort.toString)
          .replace("<rpcport>", bitcoindRpcPort.toString)
          .replace("<zmqblockport>", bitcoindZmqBlockPort.toString)
          .replace("<zmqtxport>", bitcoindZmqTxPort.toString)
          .appendedAll(defaultAddressType_opt.map(addressType => s"addresstype=$addressType\n").getOrElse(""))
          .appendedAll(changeAddressType_opt.map(addressType => s"changetype=$addressType\n").getOrElse(""))
          .appendedAll(mempoolSize_opt.map(mempoolSize => s"maxmempool=$mempoolSize\n").getOrElse(""))
          .appendedAll(mempoolMinFeerate_opt.map(mempoolMinFeerate => s"minrelaytxfee=${mempoolMinFeerate.perKB.feerate.toBtc.toBigDecimal}\n").getOrElse(""))
        if (useCookie) {
          defaultConf
            .replace("rpcuser=foo", "")
            .replace("rpcpassword=bar", "")
        } else {
          defaultConf
        }
      }
      Files.writeString(new File(PATH_BITCOIND_DATADIR.toString, "bitcoin.conf").toPath, conf)
    }

    bitcoind = s"$PATH_BITCOIND -datadir=$PATH_BITCOIND_DATADIR $startupFlags".run()
    bitcoinrpcauthmethod = if (useCookie) {
      SafeCookie(s"$PATH_BITCOIND_DATADIR/regtest/.cookie")
    } else {
      UserPassword("foo", "bar")
    }
    bitcoinrpcclient = new BasicBitcoinJsonRPCClient(Block.RegtestGenesisBlock.hash, rpcAuthMethod = bitcoinrpcauthmethod, host = "localhost", port = bitcoindRpcPort, wallet = Some(defaultWallet))
    bitcoincli = system.actorOf(Props(new Actor {
      override def receive: Receive = {
        case BitcoinReq(method) => bitcoinrpcclient.invoke(method).pipeTo(sender())
        case BitcoinReq(method, params) => bitcoinrpcclient.invoke(method, params).pipeTo(sender())
        case BitcoinReq(method, param1, param2) => bitcoinrpcclient.invoke(method, param1, param2).pipeTo(sender())
      }
    }))
  }

  def makeBitcoinCoreClient(): BitcoinCoreClient = new BitcoinCoreClient(bitcoinrpcclient, onChainKeyManager_opt = if (useEclairSigner) Some(onChainKeyManager) else None)

  def stopBitcoind(): Unit = {
    // gracefully stopping bitcoin will make it store its state cleanly to disk, which is good for later debugging
    val sender = TestProbe()
    sender.send(bitcoincli, BitcoinReq("stop"))
    sender.expectMsgType[JValue]
    bitcoind.exitValue()
  }

  def restartBitcoind(sender: TestProbe = TestProbe(), useCookie: Boolean = false, startupFlags: String = "", loadWallet: Boolean = true): Unit = {
    stopBitcoind()
    startBitcoind(useCookie = useCookie, startupFlags = startupFlags)
    waitForBitcoindUp(sender)
    if (loadWallet) {
      sender.send(bitcoincli, BitcoinReq("loadwallet", defaultWallet))
      sender.expectMsgType[JValue]
    }
  }

  def waitForBitcoindUp(sender: TestProbe): Unit = {
    logger.info(s"waiting for bitcoind to initialize...")
    awaitCond({
      sender.send(bitcoincli, BitcoinReq("getnetworkinfo"))
      // NB: while bitcoind is starting up it may accept the connection but be slow to answer (loading/verifying blocks,
      // or simply contending for cpu with the other bitcoind instances the parallel suites spawn). We must treat that
      // as a failed attempt: if we let expectMsgType throw, the AssertionError escapes awaitCond (which doesn't catch
      // exceptions raised by its condition) and the retry budget below is never actually used.
      Try(sender.expectMsgType[Any](5 second)) match {
        case Success(j: JValue) => j \ "version" match {
          case JInt(_) => true
          case _ => false
        }
        case _ => false
      }
    }, max = 3 minutes, interval = 2 seconds)
  }

  def waitForBitcoindReady(): Unit = {
    val sender = TestProbe()
    waitForBitcoindUp(sender)
    if (useEclairSigner) {
      createEclairBackedWallet(bitcoinrpcclient, onChainKeyManager)
    } else {
      sender.send(bitcoincli, BitcoinReq("createwallet", defaultWallet))
      sender.expectMsgType[JValue]
    }
    logger.info(s"generating initial blocks to wallet=$defaultWallet...")
    generateBlocks(150)
    awaitCond(currentBlockHeight(sender) >= BlockHeight(150), max = 3 minutes, interval = 2 second)
  }

  def createEclairBackedWallet(bitcoinClient: BitcoinJsonRPCClient, keyManager: OnChainKeyManager): Unit = {
    val sender = TestProbe()
    // wallet_name, disable_private_keys, blank, passphrase, avoid_reuse, descriptors, load_on_startup, external_signer
    bitcoinClient.invoke("createwallet", keyManager.walletName, true, false, "", false, true, true, false).pipeTo(sender.ref)
    sender.expectMsgType[JValue]
    val descriptors = keyManager.descriptors(0).descriptors
    bitcoinClient.invoke("importdescriptors", descriptors).pipeTo(sender.ref)
    sender.expectMsgType[JValue]
  }


  /** Generate blocks to a given address, or to our wallet if no address is provided. */
  def generateBlocks(blockCount: Int, address: Option[String] = None, timeout: FiniteDuration = 10 seconds)(implicit system: ActorSystem): Unit = {
    val sender = TestProbe()
    val addressToUse = address match {
      case Some(addr) => addr
      case None =>
        sender.send(bitcoincli, BitcoinReq("getnewaddress", "", "bech32m"))
        val JString(address) = sender.expectMsgType[JValue](timeout)
        address
    }
    sender.send(bitcoincli, BitcoinReq("generatetoaddress", blockCount, addressToUse))
    val JArray(blocks) = sender.expectMsgType[JValue](timeout)
    assert(blocks.size == blockCount)
  }

  def currentBlockHeight(sender: TestProbe = TestProbe()): BlockHeight = {
    sender.send(bitcoincli, BitcoinReq("getblockcount"))
    val JInt(blockCount) = sender.expectMsgType[JInt]
    BlockHeight(blockCount.toLong)
  }

  /** Create a new wallet and returns an RPC client to interact with it. */
  def createWallet(walletName: String, sender: TestProbe = TestProbe()): BitcoinJsonRPCClient = {
    sender.send(bitcoincli, BitcoinReq("createwallet", walletName))
    sender.expectMsgType[JValue]
    new BasicBitcoinJsonRPCClient(Block.RegtestGenesisBlock.hash, rpcAuthMethod = bitcoinrpcauthmethod, host = "localhost", port = bitcoindRpcPort, wallet = Some(walletName))
  }

  def getNewAddress(sender: TestProbe = TestProbe(), rpcClient: BitcoinJsonRPCClient = bitcoinrpcclient, addressType_opt: Option[String] = None): String = {
    addressType_opt match {
      case Some(addressType) => rpcClient.invoke("getnewaddress", "", addressType).pipeTo(sender.ref)
      case None => rpcClient.invoke("getnewaddress").pipeTo(sender.ref)
    }
    val JString(address) = sender.expectMsgType[JValue]
    address
  }

  def createExternalAddress(): (PrivateKey, String) = {
    val priv = randomKey()
    val address = computeP2WpkhAddress(priv.publicKey, Block.RegtestGenesisBlock.hash)
    (priv, address)
  }

  def sendToAddress(address: String, amount: BtcAmount): Transaction = {
    import fr.acinq.bitcoin.scalacompat.KotlinUtils._

    val amountSat = amount match {
      case amount: Satoshi => amount
      case amount: MilliBtc => amount.toSatoshi
      case amount: Btc => amount.toSatoshi
    }
    val probe = TestProbe()
    val tx = Transaction(version = 2, Nil, TxOut(amountSat, addressToPublicKeyScript(Block.RegtestGenesisBlock.hash, address).toOption.get) :: Nil, lockTime = 0)
    val client = makeBitcoinCoreClient()
    val f = for {
      minFee <- client.mempoolMinFee()
      funded <- client.fundTransaction(tx, minFee.perKw * 2)
      signed <- client.signPsbt(new Psbt(funded.tx), funded.tx.txIn.indices, Nil)
      txid <- client.publishTransaction(signed.finalTx_opt.toOption.get)
      tx <- client.getTransaction(txid)
    } yield tx
    f.pipeTo(probe.ref)
    probe.expectMsgType[Transaction]
  }

  /** Send to a given address, without generating blocks to confirm. */
  def sendToAddress(address: String, amount: BtcAmount, sender: TestProbe = TestProbe(), rpcClient: BitcoinJsonRPCClient = bitcoinrpcclient): Transaction = {
    val amountDecimal = amount match {
      case amount: Satoshi => amount.toBtc.toBigDecimal
      case amount: MilliBtc => amount.toBtc.toBigDecimal
      case amount: Btc => amount.toBigDecimal
    }
    rpcClient.invoke("sendtoaddress", address, amountDecimal).pipeTo(sender.ref)
    val JString(txid) = sender.expectMsgType[JString]
    rpcClient.invoke("getrawtransaction", txid).pipeTo(sender.ref)
    val JString(rawTx) = sender.expectMsgType[JString]
    Transaction.read(rawTx)
  }

  def signTransaction(client: BitcoinCoreClient, tx: Transaction): Future[SignTransactionResponse] = {
    import fr.acinq.bitcoin.scalacompat.KotlinUtils._
    client.signPsbt(new Psbt(tx), tx.txIn.indices, Nil).map(p => SignTransactionResponse(p.finalTx_opt.getOrElse(p.partiallySignedTx), p.finalTx_opt.isRight))
  }
}

object BitcoindService {

  case class BitcoinReq(method: String, params: Any*)

  final case class SignTransactionResponse(tx: Transaction, complete: Boolean)
}