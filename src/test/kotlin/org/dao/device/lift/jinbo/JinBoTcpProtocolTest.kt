package org.dao.device.lift.jinbo

import com.fasterxml.jackson.databind.JsonNode
import io.netty.channel.embedded.EmbeddedChannel
import org.dao.device.common.JsonHelper
import org.junit.jupiter.api.Test
import java.util.Date
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JinBoTcpProtocolTest {
  @Test
  fun `legacy protocol is the default and accepts a nonpositive string floor`() = withChannel { lift, channel ->
    assertFalse(lift.config.ver2026)
    val go = exchange(channel, 1000, """{"destFloor":"0"}""")
    assertEquals(setOf("code", "msg"), go.fieldNames().asSequence().toSet())
    assertEquals("0", go["code"].textValue())
    assertEquals(0, lift.reqs.single().destFloor)
    assertEquals("0", exchange(channel, 1001)["code"].textValue())

    val status = exchange(channel, 2000)
    assertEquals(setOf("code", "msg", "currentFloor", "doorStatus"), status.fieldNames().asSequence().toSet())
    assertEquals("1", status["currentFloor"].textValue())
    assertEquals("CLOSE", status["doorStatus"].textValue())
  }

  @Test
  fun `2026 protocol applies to the existing channel after a config update`() = withChannel { lift, channel ->
    JinBoCommandService.updateConfig(lift.config.copy(ver2026 = true, doorCount = 2))
    for (floor in listOf("0", "-1", "\"2\"", "1.5", "2147483648")) {
      val invalid = exchange(channel, 1000, """{"destFloor":$floor}""")
      assertEquals(400, invalid["retCode"].intValue())
    }
    assertTrue(lift.reqs.isEmpty())
    val go = exchange(channel, 1000, """{"destFloor":2,"doorCodes":[1]}""")
    assertEquals(setOf("retCode", "retMsg"), go.fieldNames().asSequence().toSet())
    assertTrue(go["retCode"].isIntegralNumber)
    assertEquals(0, go["retCode"].intValue())
    assertEquals("noError", go["retMsg"].textValue())
    assertEquals(listOf(1), lift.reqs.single().doorCodes)
    assertEquals(0, exchange(channel, 1001)["retCode"].intValue())

    lift.applyNextDirection(JinBoLiftStatus.Up)
    lift.doors[1].setStatus(JinBoDoorStatus.OPENING, Date(0))
    val status = exchange(channel, 2000)
    assertTrue(status["currentFloor"].isIntegralNumber)
    assertEquals(1, status["currentFloor"].intValue())
    assertEquals(2, status["destFloor"].intValue())
    assertEquals(listOf(0, 1), status["doors"].map { it["code"].intValue() })
    assertEquals(listOf(2, 3), status["doors"].map { it["openStatus"].intValue() })
    assertTrue(status["people"].isBoolean)
    assertFalse(status.has("doorStatus"))

    JinBoCommandService.updateConfig(lift.config.copy(doorCount = 1))
    lift.emc = true
    val stopped = exchange(channel, 2000)
    assertEquals(0, stopped["doors"][1]["openStatus"].intValue())
    assertTrue(stopped["fault"].booleanValue())
    assertEquals(409, exchange(channel, 1000, """{"destFloor":2}""")["retCode"].intValue())
    val internal = JinBoCommandService.close(lift.config.id)
    assertEquals("409", internal.code)
    assertEquals(JinBoResp26(409, internal.msg), internal.toResp26())
    assertEquals("1", JsonHelper.mapper.valueToTree<JsonNode>(JinBoCommandService.status(lift.config.id))["currentFloor"].textValue())
  }

  private fun withChannel(block: (JinBoRuntime, EmbeddedChannel) -> Unit) {
    val config = JsonHelper.mapper.readValue(
      """{"id":"protocol-test","port":8080,"floors":[{"index":1,"label":"1","height":0},{"index":2,"label":"2","height":3}],
        "liftSpeed":2,"openCost":1000,"closeCost":1000,"closeDelay":3000}""",
      JinBoConfig::class.java,
    )
    val lift = JinBoRuntime(config).apply { setInitialFloor() }
    JinBoServer.lifts[config.id] = lift
    val channel = EmbeddedChannel(ServerHandler(config.id, JinBoTcpServer(config.id, "127.0.0.1", config.port, false, 1)))
    try {
      block(lift, channel)
    } finally {
      channel.finishAndReleaseAll()
      JinBoServer.lifts.remove(config.id)
    }
  }

  private fun exchange(channel: EmbeddedChannel, command: Int, body: String = ""): JsonNode {
    channel.writeInbound(ProtocolMessage(1, command, body.toByteArray().size, body))
    val response = channel.readOutbound<ProtocolMessage>()
    assertEquals(command or 0x8000, response.command)
    assertEquals(1.toByte(), response.flowNo)
    assertEquals(response.data.toByteArray().size, response.dataLength)
    return JsonHelper.mapper.readTree(response.data)
  }
}
