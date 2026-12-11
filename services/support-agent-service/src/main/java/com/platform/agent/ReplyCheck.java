package com.platform.agent;

import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Checks the model's final answer before the customer sees it. The guards on tools stop wrong ACTIONS; this stops wrong WORDS
 * that code can recognise for certain:
 *  - an answer in another script (a 7B model given lots of data sometimes switches to Chinese),
 *  - an answer about an order the customer just named, written WITHOUT looking that order up (it once said "I couldn't find
 *    that order" about an order that existed, having called no tool at all), and
 *  - an order id the customer never typed and no tool ever returned (a shortened, merged or invented id).
 * It cannot judge whether a sentence is true in general; it only catches what is mechanically checkable.
 */
final class ReplyCheck {
    private ReplyCheck() {}

    /** The example id used in prompts and error messages; quoting it is fine. */
    static final String EXAMPLE_ID = "ord-1a2b3c4d-5e6f";
    private static final Pattern ORDER_ID = Pattern.compile("\\bord-[A-Za-z0-9]+(?:-[A-Za-z0-9]+)*");

    /** Null when the reply is fine, otherwise why it was rejected (written for the trace, and to tell the model). */
    static String problem(String reply, String customerText, String groundTruth) { return problem(reply, customerText, groundTruth, "", Set.of()); }

    /**
     * @param latestMessage   what the customer just wrote
     * @param idsLookedUp     order ids passed to any tool while answering that message
     */
    static String problem(String reply, String customerText, String groundTruth, String latestMessage, Set<String> idsLookedUp) {
        if (foreignLetters(reply) >= 3 && foreignLetters(customerText) == 0)
            return "the reply was not in English";
        Set<String> named = namedButNotLookedUp(latestMessage, idsLookedUp);
        if (!named.isEmpty())
            return "the customer named order " + String.join(", ", named) + " but the answer was written without looking it up. "
                 + "Call getOrder (or the tool for what they asked) with that exact id first";
        Set<String> known = ids(customerText + "\n" + groundTruth);
        known.add(EXAMPLE_ID);
        Set<String> unknown = new LinkedHashSet<>(ids(reply));
        unknown.removeAll(known);
        if (!unknown.isEmpty())
            return "the reply mentions order id(s) that no tool returned and the customer never typed: " + String.join(", ", unknown);
        return null;
    }

    /** Order ids in the customer's latest message that no tool was called with while answering it. */
    static Set<String> namedButNotLookedUp(String latestMessage, Set<String> idsLookedUp) {
        Set<String> named = new LinkedHashSet<>(ids(latestMessage));
        named.remove(EXAMPLE_ID);
        named.removeAll(idsLookedUp);
        return named;
    }

    static Set<String> ids(String text) {
        Set<String> out = new HashSet<>();
        if (text == null) return out;
        Matcher m = ORDER_ID.matcher(text);
        while (m.find()) out.add(m.group());
        return out;
    }

    /** Letters outside the Latin script (Han, Cyrillic, Arabic...). Digits, punctuation and symbols like ₹ do not count. */
    static int foreignLetters(String text) {
        if (text == null) return 0;
        int n = 0;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            if (Character.isLetter(cp)) {
                Character.UnicodeScript s = Character.UnicodeScript.of(cp);
                if (s != Character.UnicodeScript.LATIN && s != Character.UnicodeScript.COMMON && s != Character.UnicodeScript.INHERITED) n++;
            }
            i += Character.charCount(cp);
        }
        return n;
    }
}
