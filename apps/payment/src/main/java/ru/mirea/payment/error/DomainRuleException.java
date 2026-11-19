package ru.mirea.payment.error;

import java.util.Map;

public final class DomainRuleException extends AppException {
    public DomainRuleException(String message) {
        super(422, "DOMAIN_RULE_VIOLATED", message, Map.of());
    }

    public DomainRuleException(String message, Map<String, Object> details) {
        super(422, "DOMAIN_RULE_VIOLATED", message, details);
    }
}
