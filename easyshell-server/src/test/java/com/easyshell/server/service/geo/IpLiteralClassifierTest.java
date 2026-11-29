package com.easyshell.server.service.geo;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;

class IpLiteralClassifierTest {
    @ParameterizedTest
    @CsvSource({
            "10.0.0.1,private", "172.16.0.1,private", "172.31.255.255,private", "192.168.1.1,private",
            "172.15.255.255,public", "172.32.0.1,public", "127.9.8.7,loopback",
            "169.254.1.1,link_local", "100.64.0.1,reserved", "100.127.255.255,reserved",
            "0.1.2.3,reserved", "192.0.2.1,reserved", "198.51.100.1,reserved", "203.0.113.1,reserved",
            "198.18.0.1,reserved", "224.1.2.3,reserved", "255.255.255.255,reserved", "8.8.8.8,public",
            "::,reserved", "::1,loopback", "fc00::1,private", "fdff::1,private", "fe80::1,link_local",
            "febf::1,link_local", "fec0::1,reserved", "ff02::1,reserved", "2001:db8::1,reserved",
            "2001:2::1,reserved", "2002::1,reserved", "3fff::1,reserved", "64:ff9b::1,reserved",
            "2606:4700:4700::1111,public", "2001:4860:4860:0:0:0:0:8888,public",
            "::ffff:192.168.1.1,private", "::FFFF:7f00:1,loopback", "::ffff:8.8.8.8,public"
    })
    void classifiesLiteralWithoutNetwork(String input, String scope) {
        assertEquals(scope, IpLiteralClassifier.classify(input));
    }

    @ParameterizedTest
    @CsvSource({"localhost", "example.invalid", "127.1", "2130706433", "0177.0.0.1", "0x7f.0.0.1",
            "256.1.1.1", "1.2.3.4:80", "[::1]", "fe80::1%eth0", "1::2::3", ":::1", ":1:2:3:4:5:6:7",
            "1:2:3:4:5:6:7:", "1:2:3:4:5:6:7", "1:2:3:4:5:6:7:8:9", "gggg::1",
            "1:2:3:4:5:6::7:8", "::ffff:192.168.001.1", "::ffff:256.1.1.1"})
    void rejectsNonLiteralAndAmbiguousSyntax(String input) {
        assertEquals("invalid", IpLiteralClassifier.classify(input));
    }

    @Test
    void missingAndWhitespaceAreNotResolved() {
        assertEquals("unknown", IpLiteralClassifier.classify(null));
        assertEquals("unknown", IpLiteralClassifier.classify(""));
        assertEquals("unknown", IpLiteralClassifier.classify(" "));
        assertEquals("invalid", IpLiteralClassifier.classify(" 8.8.8.8"));
        assertEquals("invalid", IpLiteralClassifier.classify("8.8.8.8\n"));
        assertEquals("invalid", IpLiteralClassifier.classify("１.2.3.4"));
    }
}
