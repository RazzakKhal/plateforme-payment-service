package com.bookNDrive.payment_service.services.helpers.monetico;

import com.bookNDrive.payment_service.configuration.MoneticoProperties;
import com.bookNDrive.payment_service.entities.Payment;
import com.bookNDrive.payment_service.enums.PaymentStatus;
import com.bookNDrive.payment_service.events.PaymentCreated;
import com.bookNDrive.payment_service.exceptions.InvalidPaymentCallbackException;
import com.bookNDrive.payment_service.exceptions.PaymentNotFoundException;
import com.bookNDrive.payment_service.mappers.PaymentMapper;
import com.bookNDrive.payment_service.repositories.PaymentRepository;
import com.bookNDrive.payment_service.services.OutboxService;
import com.bookndrive.common.util.SensitiveDataMasker;
import jakarta.transaction.Transactional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Map;

@Component
@RequiredArgsConstructor
@Slf4j
public class MoneticoStatusHandler {

    private static final String SUCCESS_RETURN = "version=2\ncdr=0\n";
    private static final String FAILED_RETURN = "version=2\ncdr=1\n";


    private final PaymentRepository paymentRepository;
    private final MoneticoFormBuilder moneticoBuilder;
    private final MoneticoProperties moneticoProperties;
    private final OutboxService outboxService;
    private final PaymentMapper paymentMapper;


    @Transactional
    public String paymentStatus(Map<String, String> returnParameters) {

        try {
            String macRecu = requireParam(returnParameters, "MAC");
            String reference = requireParam(returnParameters, "reference");
            String codeRetour = returnParameters.get("code-retour");
            log.info("Callback Monetico recu reference={} codeRetour={}", reference, codeRetour);

            String dataToValidate = moneticoBuilder.dataConstructFromMoneticoReturn(returnParameters);
            String macCalcul = moneticoBuilder.generateMac(dataToValidate, moneticoProperties.key());

            var payment = paymentRepository.findByReferenceForUpdate(reference)
                    .orElseThrow(() -> new PaymentNotFoundException(reference));

            if (macCalcul.equalsIgnoreCase(macRecu)) {
                if (payment.getStatus().equals(PaymentStatus.COMPLETED) || payment.getStatus().equals(PaymentStatus.SUCCESS)) {
                    return SUCCESS_RETURN;
                }
                if ("paiement".equals(codeRetour) || "payetest".equals(codeRetour)) {
                    markAsSuccess(payment, macRecu, returnParameters);
                    outboxService.saveEventBeforePublishing(
                            new PaymentCreated(paymentMapper.paymentToPaymentDto(payment))
                    );
                    log.info("Callback Monetico traite avec succes reference={} codeRetour={}", reference, codeRetour);
                } else {
                    markAsFailed(payment, returnParameters);
                }
                return SUCCESS_RETURN;
            }

            log.warn(
                    "Signature invalide pour le callback Monetico reference={} macRecu={}",
                    reference,
                    SensitiveDataMasker.maskKeepingPrefix(macRecu, 6)
            );
            markAsInvalidSignature(payment, macRecu, returnParameters);
            return FAILED_RETURN;
        } catch (
                Exception e
        ) {
            log.error("Erreur inattendue lors du traitement de la callback: {}", e.toString());
            return FAILED_RETURN;

        }

    }

    private void markAsSuccess(Payment payment, String macRecu, Map<String, String> retourParams) {

        payment.setMacRecu(macRecu);
        payment.setRawReturnParams(retourParams.toString());
        payment.setDateValidation(ZonedDateTime.of(LocalDateTime.now(), ZoneId.of("Europe/Paris")));
        payment.setStatus(PaymentStatus.SUCCESS);
        log.info("Paiement valide reference={} status={}", payment.getReference(), PaymentStatus.SUCCESS);
        paymentRepository.save(payment);

    }

    private void markAsInvalidSignature(Payment payment, String macRecu, Map<String, String> retourParams) {

        payment.setMacRecu(macRecu);
        payment.setRawReturnParams(retourParams.toString());
        payment.setStatus(PaymentStatus.INVALID_SIGNATURE);
        paymentRepository.save(payment);
        log.warn("Paiement marque avec signature invalide reference={} status={}", payment.getReference(), PaymentStatus.INVALID_SIGNATURE);
    }

    private void markAsFailed(Payment payment, Map<String, String> retourParams) {
        payment.setRawReturnParams(retourParams.toString());
        payment.setStatus(PaymentStatus.FAILED);
        paymentRepository.save(payment);
        log.warn(
                "Paiement echoue reference={} codeRetour={} status={}",
                payment.getReference(),
                retourParams.get("code-retour"),
                PaymentStatus.FAILED
        );
    }

    private String requireParam(Map<String, String> returnParameters, String key) {
        String value = returnParameters.get(key);
        if (value == null || value.isBlank()) {
            log.warn("Parametre obligatoire absent dans le callback Monetico key={}", key);
            throw new InvalidPaymentCallbackException("Le parametre '" + key + "' est obligatoire");
        }
        return value;
    }
}
