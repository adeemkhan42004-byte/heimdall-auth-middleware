package com.srmcem.fam.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.srmcem.fam.TestProperties;
import com.srmcem.fam.config.FamProperties;
import java.math.BigDecimal;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

/**
 * The namespace rule is the whole point of this class, so it is tested without Redis
 * present: every one of these violations must be rejected before a round trip happens.
 */
@ExtendWith(MockitoExtension.class)
class SessionStoreTest {

    @Mock
    StringRedisTemplate redis;

    @Mock
    ValueOperations<String, String> valueOps;

    SessionStore store;

    private static final FamProperties PROPS =
            TestProperties.defaults();

    @BeforeEach
    void setUp() {
        store = new SessionStore(redis, PROPS);
    }

    @Nested
    @DisplayName("ephemeral keys always carry a TTL")
    class Ephemeral {

        @Test
        void writesWithTheGivenTtl() {
            when(redis.opsForValue()).thenReturn(valueOps);

            store.set("ephemeral:otp:txn-1", "483920", Duration.ofSeconds(120));

            verify(valueOps).set("ephemeral:otp:txn-1", "483920", Duration.ofSeconds(120));
        }

        @Test
        void cannotBeWrittenWithoutOne() {
            assertThatThrownBy(() -> store.set("ephemeral:otp:txn-1", "483920"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("must be written with an explicit TTL");
            verifyNoInteractions(redis);
        }

        @Test
        void rejectsANullOrNonPositiveTtl() {
            assertThatThrownBy(() -> store.set("ephemeral:otp:t", "v", null))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> store.set("ephemeral:otp:t", "v", Duration.ZERO))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> store.set("ephemeral:otp:t", "v", Duration.ofSeconds(-1)))
                    .isInstanceOf(IllegalArgumentException.class);
            verifyNoInteractions(redis);
        }
    }

    @Nested
    @DisplayName("durable keys never carry a TTL")
    class Durable {

        @Test
        void writesWithNoExpiry() {
            when(redis.opsForValue()).thenReturn(valueOps);

            store.set("durable:pubkey:user-1", "BASE64KEY");

            verify(valueOps).set("durable:pubkey:user-1", "BASE64KEY");
            verify(redis, never()).expire(anyString(), any(Duration.class));
        }

        @Test
        void cannotBeWrittenWithATtl() {
            assertThatThrownBy(
                            () -> store.set("durable:pubkey:user-1", "K", Duration.ofSeconds(60)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("must never be given a TTL");
            verifyNoInteractions(redis);
        }

        @Test
        void cannotBeExpiredLater() {
            assertThatThrownBy(() -> store.expire("durable:pubkey:user-1"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("must never be given an expiry");
            assertThatThrownBy(
                            () -> store.expire("durable:apikey:m1", Duration.ofSeconds(30)))
                    .isInstanceOf(IllegalArgumentException.class);
            verifyNoInteractions(redis);
        }
    }

    @Nested
    @DisplayName("there is no third namespace")
    class UnknownNamespace {

        @Test
        void everyOperationRejectsAnUnprefixedKey() {
            assertThatThrownBy(() -> store.set("otp:txn-1", "v", Duration.ofSeconds(10)))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> store.set("otp:txn-1", "v"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> store.get("otp:txn-1"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> store.delete("otp:txn-1"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> store.timeToLive("otp:txn-1"))
                    .isInstanceOf(IllegalArgumentException.class);
            verifyNoInteractions(redis);
        }

        @Test
        void rejectsNullAndBlankKeys() {
            assertThatThrownBy(() -> store.get(null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("null or blank");
            assertThatThrownBy(() -> store.get("   "))
                    .isInstanceOf(IllegalArgumentException.class);
            verifyNoInteractions(redis);
        }
    }

    @Test
    void expireWithoutADurationUsesTheConfiguredDefault() {
        when(redis.expire("ephemeral:session:s1", Duration.ofSeconds(900))).thenReturn(true);

        assertThat(store.expire("ephemeral:session:s1")).isTrue();
        assertThat(store.ttlSeconds()).isEqualTo(900);
    }

    @Test
    void timeToLiveIsEmptyForAKeyThatNeverExpires() {
        // Redis answers -1 for "exists but has no expiry" and -2 for "no such key".
        when(redis.getExpire("durable:pubkey:user-1")).thenReturn(-1L);
        assertThat(store.timeToLive("durable:pubkey:user-1")).isEmpty();

        when(redis.getExpire("ephemeral:otp:gone")).thenReturn(-2L);
        assertThat(store.timeToLive("ephemeral:otp:gone")).isEmpty();
    }
}
