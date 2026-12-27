/*
 * Copyright Linkworks Inc.
 * Licensed under the PolyForm Strict License 1.0.0: see the file LICENSE, or
 * <https://polyformproject.org/licenses/strict/1.0.0>.
 */
package io.fivo.engineplugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.core.type.TypeReference;

/** Each rule code with a hit and a near miss. All names and addresses are made up. */
class GuardTest {
    static final String CH = "11111111-1111-4111-8111-111111111111";
    static final String NO_PHI = "22222222-2222-4222-8222-222222222222";
    static final String EXISTS = "33333333-3333-4333-8333-333333333333";
    static final String TLS = "\"pluginProperties\":{\"" + Encryption.TLS_BLOCK + "\":";

    static RuleSet rules(String extra) throws Exception {
        return RuleSet.parse("{\"format\":1,\"version\":1,\"server_id\":\"s\",\"mode\":\"watch\",\"min_prune_days\":30,\"inside\":[\"10.0.0.0/8\",\"fd00::/8\",\".inside.example\"],"
                + "\"approved\":[{\"channel_id\":null,\"host\":\"partner.example\",\"port\":6661},{\"channel_id\":\"" + NO_PHI + "\",\"host\":\"only-there.example\",\"port\":null}],"
                + "\"channels\":{\"" + NO_PHI + "\":{\"phi\":false}}" + extra + "}");
    }

    static Map<String, Object> props(String json) throws Exception {
        return Chain.JSON.readValue(json, new TypeReference<HashMap<String, Object>>() {
        });
    }

    static String hits(String channel, String transport, String props, RuleSet rules) throws Exception {
        Guard.Input in = new Guard.Input();
        in.channelId = channel;
        Guard.Connector c = new Guard.Connector();
        c.number = 3;
        c.transport = transport;
        c.properties = props(props);
        in.connectors.add(c);
        return Guard.json(Guard.evaluate(in, rules, EXISTS::equals));
    }

    static String hit(String code) {
        return "{\"code\":\"" + code + "\",\"connector\":3}";
    }

    @Test
    void outsideWithoutTls() throws Exception {
        RuleSet r = rules("");
        String tcp = "{\"remoteAddress\":\"partner.example\",\"remotePort\":\"6661\",\"transmissionModeProperties\":{}";
        assertEquals("[" + hit("outside_no_tls") + "]", hits(CH, "TCP Sender", tcp + "}", r));
        // near misses: TLS on, an inside address, a channel without patient data
        assertEquals("[]", hits(CH, "TCP Sender", tcp + "," + TLS + "{\"isTlsManagerEnabled\":true,\"isHostnameVerificationEnabled\":true,\"crlMode\":\"HARD_FAIL\",\"ocspMode\":\"HARD_FAIL\"}}}", r));
        assertEquals("[]", hits(CH, "TCP Sender", "{\"remoteAddress\":\"10.20.30.40\",\"remotePort\":\"6661\",\"transmissionModeProperties\":{}}", r));
        assertEquals("[]", hits(CH, "HTTP Sender", "{\"host\":\"http://app.inside.example/x\"}", r));
        assertEquals("[]", hits(CH, "HTTP Sender", "{\"host\":\"http://[fd00::12]:8080/x\"}", r));
        assertEquals("[]", hits(CH, "HTTP Sender", "{\"host\":\"http://127.0.0.1:8080/x\"}", r));
        assertEquals("[]", hits(NO_PHI, "TCP Sender", tcp + "}", r));
        // a listener has no address of its own
        assertEquals("[]", hits(CH, "TCP Listener", "{\"listenerConnectorProperties\":{\"host\":\"0.0.0.0\",\"port\":\"6661\"},\"transmissionModeProperties\":{}}", r));
        // the rule switched off
        assertEquals("[]", hits(CH, "TCP Sender", tcp + "}", rules(",\"rules\":{\"outside_no_tls\":\"off\"}")));
        // an address just outside the inside block
        assertTrue(hits(CH, "HTTP Sender", "{\"host\":\"http://11.0.0.1/x\"}", r).contains("outside_no_tls"));
        assertTrue(hits(CH, "HTTP Sender", "{\"host\":\"http://notinside.example/x\"}", r).contains("outside_no_tls"));
    }

    @Test
    void newOutsideAddress() throws Exception {
        RuleSet r = rules("");
        assertEquals("[" + hit("new_outside_address") + "]", hits(CH, "HTTP Sender", "{\"host\":\"https://new.example/api\"}", r));
        // near misses: approved with its port; approved on any port for that channel
        assertEquals("[]", hits(CH, "HTTP Sender", "{\"host\":\"https://partner.example:6661/api\"}", r));
        assertEquals("[]", hits(NO_PHI, "HTTP Sender", "{\"host\":\"https://only-there.example:9443/api\"}", r));
        // approved for another port, and approved for another channel only: hits
        assertEquals("[" + hit("new_outside_address") + "]", hits(CH, "HTTP Sender", "{\"host\":\"https://partner.example:6662/api\"}", r));
        assertEquals("[" + hit("new_outside_address") + "]", hits(CH, "HTTP Sender", "{\"host\":\"https://only-there.example/api\"}", r));
    }

    @Test
    void tlsChecksOff() throws Exception {
        RuleSet r = rules("");
        String head = "{\"remoteAddress\":\"partner.example\",\"remotePort\":\"6661\",\"transmissionModeProperties\":{}," + TLS;
        assertEquals("[" + hit("tls_checks_off") + "]", hits(CH, "TCP Sender", head + "{\"isTlsManagerEnabled\":true,\"isHostnameVerificationEnabled\":false,\"crlMode\":\"HARD_FAIL\",\"ocspMode\":\"HARD_FAIL\"}}}", r));
        assertEquals("[" + hit("tls_checks_off") + "]", hits(CH, "TCP Sender", head + "{\"isTlsManagerEnabled\":true,\"isHostnameVerificationEnabled\":true,\"crlMode\":\"DISABLED\",\"ocspMode\":\"DISABLED\"}}}", r));
        // near miss: one revocation check still on
        assertEquals("[]", hits(CH, "TCP Sender", head + "{\"isTlsManagerEnabled\":true,\"isHostnameVerificationEnabled\":true,\"crlMode\":\"DISABLED\",\"ocspMode\":\"SOFT_FAIL\"}}}", r));
        // settings that are switched off check nothing and switch nothing off: the plain address is the hit
        assertEquals("[" + hit("outside_no_tls") + "]", hits(CH, "TCP Sender", head + "{\"isTlsManagerEnabled\":false,\"isHostnameVerificationEnabled\":false}}}", r));
    }

    @Test
    void retentionShort() throws Exception {
        RuleSet r = rules("");
        Guard.Input in = new Guard.Input();
        in.channelId = CH;
        in.pruneMetaDataDays = Integer.valueOf(7);
        assertEquals("[{\"code\":\"retention_short\",\"connector\":null}]", Guard.json(Guard.evaluate(in, r, EXISTS::equals)));
        in.pruneMetaDataDays = Integer.valueOf(30);
        in.pruneContentDays = Integer.valueOf(29);
        assertEquals(1, Guard.evaluate(in, r, EXISTS::equals).size());
        // near misses: at the policy, never pruned, the rule off, no policy
        in.pruneContentDays = Integer.valueOf(30);
        assertEquals(0, Guard.evaluate(in, r, EXISTS::equals).size());
        in.pruneMetaDataDays = null;
        in.pruneContentDays = null;
        assertEquals(0, Guard.evaluate(in, r, EXISTS::equals).size());
        in.pruneMetaDataDays = Integer.valueOf(1);
        assertEquals(0, Guard.evaluate(in, rules(",\"rules\":{\"retention_short\":false}"), EXISTS::equals).size());
        assertEquals(0, Guard.evaluate(in, null, EXISTS::equals).size());
    }

    @Test
    void brokenRoute() throws Exception {
        RuleSet r = rules("");
        assertEquals("[" + hit("broken_route") + "]", hits(CH, "Channel Writer", "{\"channelId\":\"44444444-4444-4444-8444-444444444444\",\"channelTemplate\":\"x\"}", r));
        assertEquals("[]", hits(CH, "Channel Writer", "{\"channelId\":\"" + EXISTS + "\",\"channelTemplate\":\"x\"}", r));
        assertEquals("[]", hits(CH, "Channel Writer", "{\"channelId\":\"none\",\"channelTemplate\":\"x\"}", r));
    }

    @Test
    void addressAtRunTime() throws Exception {
        RuleSet r = rules("");
        String only = "[" + hit("address_at_run_time") + "]";
        assertEquals(only, hits(CH, "HTTP Sender", "{\"host\":\"${partnerUrl}\"}", r));
        assertEquals(only, hits(CH, "HTTP Sender", "{\"host\":\"http://${partnerHost}/x\"}", r));
        assertEquals(only, hits(CH, "TCP Sender", "{\"remoteAddress\":\"partner.example\",\"remotePort\":\"${port}\",\"transmissionModeProperties\":{}}", r));
        assertEquals(only, hits(CH, "Channel Writer", "{\"channelId\":\"${target}\",\"channelTemplate\":\"x\"}", r));
        // near miss: ${...} in the message template is not an address
        assertEquals("[]", hits(CH, "Channel Writer", "{\"channelId\":\"" + EXISTS + "\",\"channelTemplate\":\"${message.encodedData}\"}", r));
    }

    @Test
    void whatTheGuardCannotJudgeIsNoHit() throws Exception {
        RuleSet r = rules("");
        assertEquals("[]", hits(CH, "Database Writer", "{\"url\":\"jdbc:postgresql://db.new.example:5432/made_up\"}", r));
        assertEquals("[]", hits(CH, "File Writer", "{\"scheme\":\"FILE\",\"host\":\"/var/made-up/out\",\"outputPattern\":\"a.txt\"}", r));
        assertEquals("[" + hit("outside_no_tls") + "," + hit("new_outside_address") + "]", hits(CH, "File Writer", "{\"scheme\":\"FTP\",\"schemeProperties\":{},\"host\":\"ftp.new.example/out\",\"secure\":true}", r));
        assertEquals("[]", hits(CH, "JavaScript Writer", "{\"script\":\"return 1;\"}", r));
        assertEquals("[]", hits(CH, "HTTP Sender", "{\"host\":\"http://new.example/x\"}", null));
        assertFalse(Guard.inside("10.0.0.1.example", r.inside));
    }
}
