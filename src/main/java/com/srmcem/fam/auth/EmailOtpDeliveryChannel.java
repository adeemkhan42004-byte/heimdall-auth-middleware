package com.srmcem.fam.auth;

import com.srmcem.fam.config.FamProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.mail.MailException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Component;

/**
 * Email delivery via SMTP - the channel that ships (decision D4).
 *
 * <p>No SMS gateway was budgeted, so email is primary. The body is identical to what
 * an SMS would carry, including the origin-bound suffix, which is what makes the WebOTP
 * demonstration possible from a second handset without a gateway.
 *
 * <p>Never logs the code. The message body is the only place it appears.
 *
 * <p>Every send is claimed against {@link OtpSendBudget} first. That ceiling sits here
 * rather than in a caller so nothing can route around it.
 */
@Component
public class EmailOtpDeliveryChannel implements OtpDeliveryChannel {

    private static final Logger log = LoggerFactory.getLogger(EmailOtpDeliveryChannel.class);

    private final JavaMailSender mailSender;
    private final OtpMessageComposer composer;
    private final OtpSendBudget budget;
    private final String fromAddress;

    public EmailOtpDeliveryChannel(
            JavaMailSender mailSender, OtpMessageComposer composer,
            OtpSendBudget budget, FamProperties properties) {
        this.mailSender = mailSender;
        this.composer = composer;
        this.budget = budget;
        this.fromAddress = properties.otpFromAddress();
    }

    @Override
    public void deliver(OtpChallenge challenge, String recipient) {
        // Claimed before anything is composed. A refusal here is deliberate and is not an
        // error the caller should retry - retrying is exactly how an allowance disappears.
        if (!budget.tryClaim()) {
            log.error("OTP for txn {} NOT sent: daily send budget exhausted", challenge.txnId());
            return;
        }

        SimpleMailMessage message = new SimpleMailMessage();
        // "Heimdall <no-reply@...>" - the display name is what a mail client shows.
        message.setFrom(composer.brandName() + " <" + fromAddress + ">");
        message.setTo(recipient);
        message.setSubject(composer.subject(challenge));
        message.setText(composer.body(challenge));

        try {
            mailSender.send(message);
        } catch (MailException e) {
            // Undeliverable means unauthenticated. Surfaced, never swallowed.
            throw new OtpDeliveryException(
                    "could not deliver OTP for txn " + challenge.txnId() + " to " + recipient, e);
        }
        log.info("OTP for txn {} delivered over {} to {}",
                challenge.txnId(), channelName(), recipient);
    }

    @Override
    public String channelName() {
        return "email";
    }
}
