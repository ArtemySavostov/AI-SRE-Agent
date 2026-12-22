package ru.savostov.sre_platform.recovery;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import lombok.Getter;
import lombok.Setter;
import java.util.UUID;

@Component
@ConfigurationProperties(prefix = "sre.recovery")
@Getter @Setter
public class RecoverySettings {
    private boolean enabled;
    private UUID serviceId;
    private String containerName = "petclinic-demo-app-1";
    private String webhookToken = "";
    private int verificationSeconds = 120;

    public void validate() {
        if (serviceId == null || !containerName.matches("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,127}")
                || webhookToken.length() < 32 || verificationSeconds < 5 || verificationSeconds > 300)
            throw new IllegalStateException("Recovery requires service-id, a valid container-name, a webhook token of at least 32 characters, and verification-seconds 5–300");
    }
}
