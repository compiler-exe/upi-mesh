package com.upimesh.server

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.upimesh.shared.Bytes
import com.upimesh.shared.EcKeys
import com.upimesh.shared.OfflineWallet
import com.upimesh.shared.SignedWalletCertificate
import com.upimesh.shared.SoftwareSigner
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * Boots the whole Spring app (real H2 database, real JDBC store) and drives it over HTTP,
 * exactly as the Android app and the website do.
 */
@SpringBootTest(properties = ["upi.keys-file=build/test-server-keys.properties", "upi.seed-demo-data=false"])
@AutoConfigureMockMvc
class ApiIntegrationTest {

    @Autowired lateinit var mvc: MockMvc
    @Autowired lateinit var json: ObjectMapper

    private fun postJson(url: String, body: Any, vararg headers: Pair<String, String>): Pair<Int, JsonNode> {
        val req = post(url).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body))
        headers.forEach { (k, v) -> req.header(k, v) }
        val res = mvc.perform(req).andReturn().response
        return res.status to json.readTree(res.contentAsString.ifEmpty { "{}" })
    }

    private fun getJson(url: String): JsonNode = json.readTree(mvc.perform(get(url)).andReturn().response.contentAsString)

    @Test
    fun fullOfflinePaymentOverHttp() {
        // 1. two users
        assertEquals(201, postJson("/api/users", mapOf("vpa" to "it-alice@demo", "name" to "Alice", "pin" to "1234", "openingBalancePaise" to 300_000)).first)
        assertEquals(201, postJson("/api/users", mapOf("vpa" to "it-bob@demo", "name" to "Bob", "pin" to "4321")).first)
        val (dupStatus, dupBody) = postJson("/api/users", mapOf("vpa" to "it-alice@demo", "name" to "A", "pin" to "1234"))
        assertEquals(409, dupStatus)
        assertEquals("user_exists", dupBody["error"].asText())

        // 2. alice's phone registers its key, bob's phone too (bob's will act as bridge)
        val alicePhone = SoftwareSigner.generate()
        val (regStatus, reg) = postJson("/api/devices", mapOf("vpa" to "it-alice@demo", "pin" to "1234", "publicKey" to Bytes.b64(alicePhone.publicKey.encoded), "label" to "Pixel"))
        assertEquals(201, regStatus)
        val aliceDevice = reg["device"]["deviceId"].asText()
        val serverEncKey = EcKeys.publicKeyFromBytes(Bytes.unb64(reg["serverKeys"]["encryptionPublicKey"].asText()))
        val bobReg = postJson("/api/devices", mapOf("vpa" to "it-bob@demo", "pin" to "4321", "publicKey" to Bytes.b64(EcKeys.generate().public.encoded))).second
        val bobDevice = bobReg["device"]["deviceId"].asText()
        val bobToken = bobReg["bridgeToken"].asText()

        // 3. alice loads ₹1,000 into the offline wallet (and a wrong PIN is refused)
        assertEquals(401, postJson("/api/wallet/load", mapOf("deviceId" to aliceDevice, "pin" to "0000", "amountPaise" to 100_000)).first)
        val (loadStatus, wallet) = postJson("/api/wallet/load", mapOf("deviceId" to aliceDevice, "pin" to "1234", "amountPaise" to 100_000))
        assertEquals(200, loadStatus)
        assertEquals(200_000, wallet["user"]["balancePaise"].asLong())
        val cert = SignedWalletCertificate.fromBytes(Bytes.unb64(wallet["certificate"]["certificate"].asText()))

        // 4. offline: alice pays bob ₹250
        val created = OfflineWallet(100_000, 1, cert).pay(alicePhone, "it-alice@demo", aliceDevice, "it-bob@demo", 25_000, serverEncKey, System.currentTimeMillis())
        val packetB64 = Bytes.b64(created.packet.toBytes())

        // 5. upload without a valid token is refused
        assertEquals(401, postJson("/api/bridge/ingest", mapOf("packet" to packetB64), "X-Device-Id" to bobDevice, "Authorization" to "Bearer nope").first)

        // 6. five uploads of the same packet at the same moment: exactly one settles
        val pool = Executors.newFixedThreadPool(5)
        val outcomes = (1..5).map {
            pool.submit(Callable {
                postJson("/api/bridge/ingest", mapOf("packet" to packetB64), "X-Device-Id" to bobDevice, "Authorization" to "Bearer $bobToken").second["outcome"].asText()
            })
        }.map { it.get() }
        pool.shutdown()
        assertEquals(1, outcomes.count { it == "SETTLED" })
        assertEquals(4, outcomes.count { it == "DUPLICATE" })

        // 7. balances and ledger
        assertEquals(25_000, getJson("/api/users/it-bob@demo")["user"]["balancePaise"].asLong())
        assertEquals(75_000, getJson("/api/users/it-alice@demo")["devices"][0]["walletBalancePaise"].asLong())
        val settlement = getJson("/api/transactions/${created.payment.instruction.paymentId}")
        assertEquals("SETTLED", settlement["status"].asText())
        assertEquals(bobDevice, settlement["bridgeDeviceId"].asText())
    }

    @Test
    fun errorsUseOneShape() {
        mvc.perform(get("/api/users/nobody@demo")).andExpect(status().isNotFound)
        val (s, body) = postJson("/api/users", mapOf("vpa" to "BAD VPA", "name" to "x", "pin" to "1234"))
        assertEquals(400, s)
        assertEquals("invalid_vpa", body["error"].asText())
        val malformed = mvc.perform(post("/api/users").contentType(MediaType.APPLICATION_JSON).content("{not json")).andReturn().response
        assertEquals(400, malformed.status)
        assertEquals("ok", getJson("/api/status")["status"].asText())
    }
}
