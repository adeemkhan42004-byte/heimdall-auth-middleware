package com.srmcem.fam.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;

import com.srmcem.fam.TestProperties;
import com.srmcem.fam.config.FamProperties;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mail.MailSendException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;

@ExtendWith(MockitoExtension.class)
class EmailOtpDeliveryChannelTest {

    private static final FamProperties PROPS = TestProperties.defaults();

    @Mock
    JavaMailSender mailSender;

    @Mock
    com.srmcem.fam.session.SessionStore sessionStore;

    /** Budget disabled: TestProperties sets the daily limit to 0, so Redis is never asked. */
    private EmailOtpDeliveryChannel channel() {
        return new EmailOtpDeliveryChannel(
                mailSender, new OtpMessageComposer(PROPS),
                new OtpSendBudget(sessionStore, PROPS), PROPS);
    }

    /** A channel whose budget is already spent. */
    private EmailOtpDeliveryChannel channelOutOfBudget() {
        FamProperties capped = TestProperties.withDailyBudget(1);
        org.mockito.Mockito.when(sessionStore.increment(
                        org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.anyLong()))
                .thenReturn(2L);                     // already past a limit of 1
        return new EmailOtpDeliveryChannel(
                mailSender, new OtpMessageComposer(capped),
                new OtpSendBudget(sessionStore, capped), capped);
    }

    @Test
    @org.junit.jupiter.api.DisplayName("nothing is sent once the daily budget is spent")
    void refusesWhenBudgetIsSpent() {
        channelOutOfBudget().deliver(challenge(), "customer@example.test");

        // The whole point: no message reaches the provider.
        org.mockito.Mockito.verify(mailSender, org.mockito.Mockito.never())
                .send(org.mockito.ArgumentMatchers.any(
                        org.springframework.mail.SimpleMailMessage.class));
    }

    private static OtpChallenge challenge() {
        return new OtpChallenge("txn-1", "chal-1", "483920", Duration.ofSeconds(120));
    }

    @Test
    void sendsAMessageEndingInTheOriginBoundSuffix() {
        channel().deliver(challenge(), "customer@example.test");

        ArgumentCaptor<SimpleMailMessage> sent = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(mailSender).send(sent.capture());
        SimpleMailMessage msg = sent.getValue();

        assertThat(msg.getFrom()).isEqualTo("Heimdall <no-reply@test.local>");
        assertThat(msg.getTo()).containsExactly("customer@example.test");
        assertThat(msg.getSubject()).contains("483920");
        assertThat(msg.getText()).endsWith("@example.ngrok-free.dev #483920");
    }

    @Test
    void aFailedSendIsSurfacedNotSwallowed() {
        doThrow(new MailSendException("smtp down"))
                .when(mailSender).send(any(SimpleMailMessage.class));

        assertThatThrownBy(() -> channel().deliver(challenge(), "customer@example.test"))
                .isInstanceOf(OtpDeliveryException.class)
                .hasMessageContaining("txn-1");
    }

    @Test
    void reportsItsChannelName() {
        assertThat(channel().channelName()).isEqualTo("email");
    }
}
