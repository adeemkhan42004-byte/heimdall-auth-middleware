package com.srmcem.fam.biometric;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.srmcem.fam.session.SessionStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * The half of the P10 checkpoint that can be asserted without a phone: a registration is
 * written to the durable namespace and carries no expiry.
 *
 * <p>A TTL here would delete a registered fingerprint overnight and present, days later, as
 * a WebAuthn bug rather than as an expiry - the single most expensive failure available in
 * this project, and the reason the namespace rule exists at all.
 *
 * <p>Also covers holding several authenticators for one account. That is not a convenience:
 * the store previously kept one credential per user and {@code save} overwrote it, so
 * enrolling a computer destroyed an already-registered phone with no error and no log. The
 * tests below pin the behaviour that replaced it.
 */
@SpringBootTest
@EnabledIf("com.srmcem.fam.RedisAvailable#isReachable")
class CredentialStoreTest {

    private static final String USER = "test-user-p10";
    private static final String PHONE_ID = "Y3JlZC1pZC1kZW1v";
    private static final String LAPTOP_ID = "Y3JlZC1pZC1sYXB0b3A";
    private static final String RP_ID = "example.ngrok-free.dev";

    @Autowired
    CredentialStore store;

    @Autowired
    SessionStore sessionStore;

    @AfterEach
    void clean() {
        store.delete(USER);
    }

    private static StoredCredential credential(String credentialId, long signCount) {
        return new StoredCredential(
                USER, credentialId, "BASE64-ATTESTED-CREDENTIAL-DATA",
                signCount, RP_ID, System.currentTimeMillis());
    }

    private static StoredCredential sample() {
        return credential(PHONE_ID, 7L);
    }

    /* ------------------------------------------------------ the P10 guarantee */

    @Test
    @DisplayName("a registration round-trips intact")
    void roundTrips() {
        store.save(sample());

        assertThat(store.find(USER, PHONE_ID)).isPresent().get().satisfies(c -> {
            assertThat(c.userId()).isEqualTo(USER);
            assertThat(c.credentialId()).isEqualTo(PHONE_ID);
            assertThat(c.attestedCredentialData()).isEqualTo("BASE64-ATTESTED-CREDENTIAL-DATA");
            assertThat(c.signCount()).isEqualTo(7L);
            assertThat(c.rpId()).isEqualTo(RP_ID);
        });
    }

    @Test
    @DisplayName("the key is durable and has NO expiry - the P10 guarantee")
    void registrationNeverExpires() {
        store.save(sample());

        String key = store.keyFor(USER);
        assertThat(key).startsWith("durable:pubkey:");
        assertThat(sessionStore.timeToLive(key))
                .as("a registered public key must never carry a TTL")
                .isEmpty();
    }

    @Test
    @DisplayName("an unregistered user is absent, not an error")
    void unknownUserIsEmpty() {
        assertThat(store.findAll("nobody-at-all")).isEmpty();
        assertThat(store.isRegistered("nobody-at-all")).isFalse();
        assertThat(store.findAll(null)).isEmpty();
        assertThat(store.findAll("  ")).isEmpty();
        assertThat(store.find(USER, null)).isEmpty();
    }

    @Test
    @DisplayName("the signature counter can be advanced, for the P11 clone check")
    void signCountAdvances() {
        store.save(sample());

        store.save(store.find(USER, PHONE_ID).orElseThrow().withSignCount(42L));

        assertThat(store.find(USER, PHONE_ID)).get()
                .extracting(StoredCredential::signCount).isEqualTo(42L);
        assertThat(store.count(USER))
                .as("advancing a counter must not enrol a second copy of the same device")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("unreadable stored data reads as unregistered rather than throwing")
    void corruptDataIsTreatedAsAbsent() {
        sessionStore.set(store.keyFor(USER), "this is not json");

        // Recoverable: the customer re-enrols. Throwing would lock them out of a
        // perfectly good authenticator over a serialisation change.
        assertThat(store.findAll(USER)).isEmpty();
        assertThat(store.isRegistered(USER)).isFalse();
    }

    /* ------------------------------------------------ more than one device */

    @Test
    @DisplayName("a phone and a computer are both held, and neither displaces the other")
    void twoDevicesCoexist() {
        store.save(credential(PHONE_ID, 3L));
        store.save(credential(LAPTOP_ID, 0L));

        assertThat(store.count(USER)).isEqualTo(2);
        assertThat(store.credentialIds(USER)).containsExactly(PHONE_ID, LAPTOP_ID);
        assertThat(store.find(USER, PHONE_ID)).isPresent();
        assertThat(store.find(USER, LAPTOP_ID))
                .as("enrolling a second device must not have overwritten the first")
                .isPresent();
    }

    @Test
    @DisplayName("each device keeps its own signature counter")
    void countersAreTrackedPerDevice() {
        store.save(credential(PHONE_ID, 3L));
        store.save(credential(LAPTOP_ID, 0L));

        store.save(store.find(USER, PHONE_ID).orElseThrow().withSignCount(9L));

        assertThat(store.find(USER, PHONE_ID)).get()
                .extracting(StoredCredential::signCount).isEqualTo(9L);
        assertThat(store.find(USER, LAPTOP_ID)).get()
                .as("advancing one device's counter must not touch another's - crediting "
                        + "the wrong one would both miss a clone and refuse a real device")
                .extracting(StoredCredential::signCount).isEqualTo(0L);
    }

    @Test
    @DisplayName("re-enrolling the same device updates it rather than duplicating it")
    void sameDeviceIsUpdatedInPlace() {
        store.save(credential(PHONE_ID, 1L));
        store.save(credential(PHONE_ID, 5L));

        assertThat(store.count(USER)).isEqualTo(1);
        assertThat(store.find(USER, PHONE_ID)).get()
                .extracting(StoredCredential::signCount).isEqualTo(5L);
    }

    @Test
    @DisplayName("one device can be removed while the others keep working")
    void removingOneLeavesTheRest() {
        store.save(credential(PHONE_ID, 1L));
        store.save(credential(LAPTOP_ID, 1L));

        assertThat(store.delete(USER, PHONE_ID)).isTrue();

        assertThat(store.count(USER)).isEqualTo(1);
        assertThat(store.find(USER, PHONE_ID)).isEmpty();
        assertThat(store.find(USER, LAPTOP_ID)).isPresent();
        assertThat(store.isRegistered(USER)).isTrue();
    }

    @Test
    @DisplayName("removing an unknown device changes nothing and reports so")
    void removingAnUnknownDeviceIsHarmless() {
        store.save(credential(PHONE_ID, 1L));

        assertThat(store.delete(USER, "not-a-registered-credential")).isFalse();
        assertThat(store.count(USER)).isEqualTo(1);
    }

    @Test
    @DisplayName("removing the last device leaves the account unregistered, not empty-listed")
    void removingTheLastDeviceClearsTheKey() {
        store.save(credential(PHONE_ID, 1L));

        assertThat(store.delete(USER, PHONE_ID)).isTrue();

        assertThat(store.isRegistered(USER)).isFalse();
        assertThat(sessionStore.get(store.keyFor(USER)))
                .as("an empty array would look registered to anything checking the key")
                .isEmpty();
    }

    @Test
    @DisplayName("enrolment is capped, because this key never expires")
    void enrolmentIsCapped() {
        for (int i = 0; i < CredentialStore.MAX_PER_USER; i++) {
            store.save(credential("credential-number-" + i, 0L));
        }
        assertThat(store.count(USER)).isEqualTo(CredentialStore.MAX_PER_USER);

        assertThatThrownBy(() -> store.save(credential("one-too-many", 0L)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("maximum");

        assertThat(store.count(USER))
                .as("a refused enrolment must not have partially written")
                .isEqualTo(CredentialStore.MAX_PER_USER);
    }

    @Test
    @DisplayName("a device enrolled before the store held lists still works")
    void legacySingleCredentialIsStillReadable() throws Exception {
        // Exactly what the previous implementation wrote: one bare object, not an array.
        String legacy = """
                {"userId":"%s","credentialId":"%s",\
                "attestedCredentialData":"BASE64-ATTESTED-CREDENTIAL-DATA",\
                "signCount":4,"rpId":"%s","registeredAtEpochMs":1750000000000}\
                """.formatted(USER, PHONE_ID, RP_ID);
        sessionStore.set(store.keyFor(USER), legacy);

        assertThat(store.findAll(USER))
                .as("an already-enrolled device must not appear to have been forgotten")
                .hasSize(1);
        assertThat(store.find(USER, PHONE_ID)).get()
                .extracting(StoredCredential::signCount).isEqualTo(4L);

        // And the next write promotes it to the list form without losing it.
        store.save(credential(LAPTOP_ID, 0L));
        assertThat(store.credentialIds(USER)).containsExactly(PHONE_ID, LAPTOP_ID);
    }
}
