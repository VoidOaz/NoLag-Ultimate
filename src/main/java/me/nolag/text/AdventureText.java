package me.nolag.text;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class AdventureText {

    private static final int CACHE_LIMIT = 512;
    private static final int MAX_CACHED_INPUT_LENGTH = 512;
    private static final Map<String, Component> CACHE = new LinkedHashMap<>(256, 0.75F, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Component> eldest) {
            return size() > CACHE_LIMIT;
        }
    };
    private static final MiniMessage MINI_MESSAGE = MiniMessage.builder().strict(false).build();
    private static final LegacyComponentSerializer AMPERSAND = LegacyComponentSerializer.builder()
            .character('&')
            .hexColors()
            .build();
    private static final LegacyComponentSerializer SECTION = LegacyComponentSerializer.builder()
            .character('\u00a7')
            .hexColors()
            .build();
    private static final PlainTextComponentSerializer PLAIN = PlainTextComponentSerializer.plainText();
    private static final Pattern AMPERSAND_FORMAT = Pattern.compile("(?i)&(?:[0-9A-FK-OR]|#[0-9A-F]{6}|x(?:&[0-9A-F]){6})");
    private static final Pattern BUNGEE_HEX_TOKEN = Pattern.compile("(?i)(?:&x(?:&[0-9A-F]){6}|\u00a7x(?:\u00a7[0-9A-F]){6})");
    private static final Pattern LEGACY_TOKEN = Pattern.compile("(?i)[&\u00a7](?:([0-9A-FK-OR])|#([0-9A-F]{6})|x((?:[&\u00a7][0-9A-F]){6}))");
    private static final Pattern MINI_MESSAGE_TAG = Pattern.compile("<(/?!?)([a-zA-Z][a-zA-Z0-9_-]*|#[0-9a-fA-F]{6})(?::[^<>]*)?>");
    private static final Set<String> KNOWN_MINIMESSAGE_TAGS = Set.of(
            "black", "dark_blue", "dark_green", "dark_aqua", "dark_red", "dark_purple",
            "gold", "gray", "grey", "dark_gray", "dark_grey", "blue", "green", "aqua",
            "red", "light_purple", "yellow", "white", "color", "colour", "c", "shadow",
            "bold", "b", "italic", "em", "i", "underlined", "u", "strikethrough", "st",
            "obfuscated", "obf", "reset", "r", "click", "hover", "key", "lang", "lang_or",
            "tr", "translate", "translatable", "insertion", "insert", "rainbow", "gradient",
            "transition", "font", "newline", "br", "pre", "selector", "sel", "score",
            "nbt", "data", "pride", "head", "sprite"
    );

    private AdventureText() {
    }

    private static boolean hasMiniMessageTag(String input) {
        Matcher matcher = MINI_MESSAGE_TAG.matcher(input);
        while (matcher.find()) {
            String tag = matcher.group(2);
            if (tag.charAt(0) == '#' || KNOWN_MINIMESSAGE_TAGS.contains(tag.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    public static Component deserialize(String input) {
        if (input == null || input.isEmpty()) {
            return Component.empty();
        }
        synchronized (CACHE) {
            Component cached = CACHE.get(input);
            if (cached != null) {
                return cached;
            }
        }
        Component parsed = parse(input);
        if (input.length() <= MAX_CACHED_INPUT_LENGTH) {
            synchronized (CACHE) {
                Component existing = CACHE.get(input);
                if (existing != null) {
                    return existing;
                }
                CACHE.put(input, parsed);
            }
        }
        return parsed;
    }

    public static void clearCache() {
        synchronized (CACHE) {
            CACHE.clear();
        }
    }

    private static Component parse(String input) {
        boolean hasSection = input.indexOf('\u00a7') >= 0;
        boolean hasAmpersand = input.indexOf('&') >= 0 && AMPERSAND_FORMAT.matcher(input).find();
        boolean hasMiniMessage = input.indexOf('<') >= 0 && hasMiniMessageTag(input);

        try {
            if (hasMiniMessage) {
                if (hasSection || hasAmpersand) {
                    return MINI_MESSAGE.deserialize(legacyToMiniMessage(input));
                }
                return MINI_MESSAGE.deserialize(input);
            }
            if (hasAmpersand) {
                return AMPERSAND.deserialize(hasSection ? input.replace('\u00a7', '&') : input);
            }
            if (hasSection) {
                return SECTION.deserialize(input);
            }
            return Component.text(input);
        } catch (RuntimeException | LinkageError failure) {
            return fallback(input);
        }
    }

    private static Component fallback(String input) {
        try {
            return AMPERSAND.deserialize(input.replace('\u00a7', '&'));
        } catch (RuntimeException | LinkageError ignored) {
            return Component.text(input);
        }
    }

    public static Component prefixed(String prefix, String message) {
        if (prefix == null || prefix.isEmpty()) {
            return deserialize(message);
        }
        if (message == null || message.isEmpty()) {
            return deserialize(prefix);
        }
        return deserialize(prefix).append(deserialize(message));
    }

    private static String legacyToMiniMessage(String input) {
        Matcher matcher = LEGACY_TOKEN.matcher(input);
        StringBuilder out = new StringBuilder(input.length() + 32);
        while (matcher.find()) {
            String replacement;
            String code = matcher.group(1);
            String hex = matcher.group(2);
            String bungeeHex = matcher.group(3);
            if (hex != null) {
                replacement = "<!b><!i><!u><!st><!obf><#" + hex + ">";
            } else if (bungeeHex != null) {
                StringBuilder hexDigits = new StringBuilder(6);
                for (int i = 1; i < bungeeHex.length(); i += 2) {
                    hexDigits.append(bungeeHex.charAt(i));
                }
                replacement = "<!b><!i><!u><!st><!obf><#" + hexDigits + ">";
            } else if (code != null) {
                replacement = switch (Character.toLowerCase(code.charAt(0))) {
                    case '0' -> "<!b><!i><!u><!st><!obf><black>";
                    case '1' -> "<!b><!i><!u><!st><!obf><dark_blue>";
                    case '2' -> "<!b><!i><!u><!st><!obf><dark_green>";
                    case '3' -> "<!b><!i><!u><!st><!obf><dark_aqua>";
                    case '4' -> "<!b><!i><!u><!st><!obf><dark_red>";
                    case '5' -> "<!b><!i><!u><!st><!obf><dark_purple>";
                    case '6' -> "<!b><!i><!u><!st><!obf><gold>";
                    case '7' -> "<!b><!i><!u><!st><!obf><gray>";
                    case '8' -> "<!b><!i><!u><!st><!obf><dark_gray>";
                    case '9' -> "<!b><!i><!u><!st><!obf><blue>";
                    case 'a' -> "<!b><!i><!u><!st><!obf><green>";
                    case 'b' -> "<!b><!i><!u><!st><!obf><aqua>";
                    case 'c' -> "<!b><!i><!u><!st><!obf><red>";
                    case 'd' -> "<!b><!i><!u><!st><!obf><light_purple>";
                    case 'e' -> "<!b><!i><!u><!st><!obf><yellow>";
                    case 'f' -> "<!b><!i><!u><!st><!obf><white>";
                    case 'k' -> "<obfuscated>";
                    case 'l' -> "<bold>";
                    case 'm' -> "<strikethrough>";
                    case 'n' -> "<underlined>";
                    case 'o' -> "<italic>";
                    case 'r' -> "<reset>";
                    default -> throw new IllegalStateException("Unexpected legacy code: " + code);
                };
            } else {
                replacement = matcher.group(0);
            }
            matcher.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    public static String escapeTags(String input) {
        return input == null || input.isEmpty() ? "" : MINI_MESSAGE.escapeTags(input);
    }

    public static String escapeLegacy(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        String withoutBungeeHex = BUNGEE_HEX_TOKEN.matcher(input).replaceAll("");
        String stripped = LEGACY_TOKEN.matcher(withoutBungeeHex).replaceAll("");
        return stripped.indexOf('\u00a7') >= 0 ? stripped.replace("\u00a7", "") : stripped;
    }

    public static Component literal(String input) {
        return input == null ? Component.empty() : Component.text(input);
    }

    public static String plain(Component component) {
        return component == null ? "" : PLAIN.serialize(component);
    }

    public static String legacySection(Component component) {
        return component == null ? "" : SECTION.serialize(component);
    }
}
