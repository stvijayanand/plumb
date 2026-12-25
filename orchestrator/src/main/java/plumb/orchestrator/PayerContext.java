package plumb.orchestrator;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The optional payer and payment-method details a merchant sends with a payment (design doc
 * section 6): what the risk service's rules read, kept as the merchant sent them. Every field
 * inside each object is optional too; an unknown field, a wrong type or an invalid value is a 400
 * before anything is saved.
 */
final class PayerContext {

    private PayerContext() {}

    static final int MAX_TEXT = 128;

    private static final Set<String> COUNTRIES = Set.of(Locale.getISOCountries());
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** The payer: the merchant's own reference for them, their country and IP address. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Payer(String reference, String country, String ip) {}

    /** The payment method: the PSP's fingerprint for the card or account, and the card's issuing country. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record PaymentMethod(String fingerprint, String country) {}

    /** What a request carries, either object absent (null), or the error that makes it invalid. */
    record Read(Payer payer, PaymentMethod paymentMethod, String error) {

        boolean valid() {
            return error == null;
        }
    }

    static Read read(JsonNode request) {
        Payer payer = null;
        PaymentMethod method = null;
        if (request.has("payer")) {
            JsonNode node = request.path("payer");
            if (!isObjectOf(node, "reference", "country", "ip")) {
                return invalid("payer_invalid");
            }
            String reference = text(node, "reference");
            String country = text(node, "country");
            String ip = text(node, "ip");
            if ((node.has("reference") && !validText(reference))
                    || (node.has("country") && !validCountry(country))
                    || (node.has("ip") && !validIp(ip))) {
                return invalid("payer_invalid");
            }
            payer = new Payer(reference, country, ip);
        }
        if (request.has("payment_method")) {
            JsonNode node = request.path("payment_method");
            if (!isObjectOf(node, "fingerprint", "country")) {
                return invalid("payment_method_invalid");
            }
            String fingerprint = text(node, "fingerprint");
            String country = text(node, "country");
            if ((node.has("fingerprint") && !validText(fingerprint))
                    || (node.has("country") && !validCountry(country))) {
                return invalid("payment_method_invalid");
            }
            method = new PaymentMethod(fingerprint, country);
        }
        return new Read(payer, method, null);
    }

    private static Read invalid(String error) {
        return new Read(null, null, error);
    }

    private static boolean isObjectOf(JsonNode node, String... fields) {
        if (!node.isObject()) {
            return false;
        }
        Set<String> allowed = Set.of(fields);
        return node.propertyNames().stream().allMatch(allowed::contains);
    }

    /** The field's text, or null if it is absent or not a string. */
    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isString() ? value.asString() : null;
    }

    private static boolean validText(String value) {
        return value != null && !value.isEmpty() && value.length() <= MAX_TEXT;
    }

    private static boolean validCountry(String value) {
        return value != null && COUNTRIES.contains(value);
    }

    /** An IPv4 dotted quad or an IPv6 literal; never resolved as a name. */
    static boolean validIp(String value) {
        if (value == null || value.isEmpty() || value.length() > 45) {
            return false;
        }
        if (value.indexOf(':') < 0) {
            String[] parts = value.split("\\.", -1);
            if (parts.length != 4) {
                return false;
            }
            for (String part : parts) {
                if (part.isEmpty() || part.length() > 3 || !part.chars().allMatch(c -> c >= '0' && c <= '9')
                        || Integer.parseInt(part) > 255) {
                    return false;
                }
            }
            return true;
        }
        if (!value.chars().allMatch(c -> Character.digit(c, 16) >= 0 || c == ':' || c == '.')) {
            return false;
        }
        try {
            // A literal containing ':' is parsed, never looked up.
            return InetAddress.getByName(value) != null;
        } catch (UnknownHostException e) {
            return false;
        }
    }

    /** The JSON stored for an object, or null for none. */
    static String json(Object value) {
        return value == null ? null : JSON.writeValueAsString(value);
    }

    static Payer payer(String json) {
        return json == null ? null : JSON.readValue(json, Payer.class);
    }

    static PaymentMethod paymentMethod(String json) {
        return json == null ? null : JSON.readValue(json, PaymentMethod.class);
    }
}
