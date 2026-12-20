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

package fr.acinq.eclair.blockchain.bitcoind.rpc

import akka.actor.{ActorSystem, Props}
import akka.pattern.ask
import akka.util.Timeout
import fr.acinq.bitcoin.scalacompat.BlockHash
import fr.acinq.eclair.KamonExt
import fr.acinq.eclair.blockchain.Monitoring.Metrics
import org.json4s.JsonAST

import scala.concurrent.duration._
import scala.concurrent.{ExecutionContext, Future}

class BatchingBitcoinJsonRPCClient(rpcClient: BasicBitcoinJsonRPCClient)(implicit system: ActorSystem, ec: ExecutionContext) extends BitcoinJsonRPCClient {
  // @formatter:off
  override def chainHash: BlockHash = rpcClient.chainHash
  override def wallet: Option[String] = rpcClient.wallet
  // @formatter:on

  implicit val timeout: Timeout = Timeout(1 hour)

  private val batchingClient = system.actorOf(Props(new BatchingClient(rpcClient)), name = "batching-client")

  override def invoke(method: String, params: Any*)(implicit ec: ExecutionContext): Future[JsonAST.JValue] = send(method, params)

  override def invokeNamed(method: String, params: Map[String, Any])(implicit ec: ExecutionContext): Future[JsonAST.JValue] = send(method, params)

  private def send(method: String, params: Any): Future[JsonAST.JValue] = {
    KamonExt.timeFuture(Metrics.RpcBatchInvokeDuration.withoutTags()) {
      val request = JsonRPCRequest(id = JsonRPCRequest.nextRequestId(), method = method, params = params)
      (batchingClient ? request).mapTo[JsonAST.JValue]
    }
  }

}
