package com.newsreel.common.config;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

/** ADR-0081: the product, the component and the bot's page; nothing personal. */
public class UserAgentTest {

    @Test
    public void namesTheBotPageWhenSet() {
        assertEquals("Newsreel/1.0 FeedPoller (+https://newsreel.example/bot)",
                UserAgent.of("FeedPoller", " https://newsreel.example/bot "));
    }

    @Test
    public void staysPlainWithoutIt() {
        assertEquals("Newsreel/1.0 IndexSync", UserAgent.of("IndexSync", null));
        assertEquals("Newsreel/1.0 IndexSync", UserAgent.of("IndexSync", " "));
    }
}
