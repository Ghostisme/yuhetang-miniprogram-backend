package com.yuwatang.reservation;

import java.util.*;
import java.util.random.RandomGenerator;

/** Pure selection rules: no database, HTTP or clock access, so every combination can be tested directly. */
final class LotteryRules {
    private LotteryRules() {}
    static final int NORMAL_WEIGHT = 100, MAX_WEIGHT = 10000;
    /** Upper bound after stacked multipliers; keeps the next multiplication and the total of all people within long. */
    static final long WEIGHT_CAP = 1_000_000_000_000L;

    record Person(String id, String dept, String label, Set<String> tags, String hireDate,
                  boolean drawable, boolean signed, int weight) {}
    /** pool: empty means everyone; reserved: first choice for this prize, in order. */
    record Prize(String id, String code, int remaining, Set<String> pool, List<String> reserved) {}
    /**
     * match: TAG, DEPT, LABEL or HIRED_AFTER. effect: ONLY_PRIZES, EXCLUDE_PRIZES or WEIGHT (percent multiplier).
     * matchBlank applies HIRED_AFTER to people whose hire date is unknown.
     */
    record Rule(boolean enabled, String match, String value, boolean matchBlank, String effect,
                Set<String> prizes, int percent) {
        boolean applies(Person p) {
            if (!enabled) return false;
            return switch (match) {
                case "TAG" -> p.tags().contains(value);
                case "DEPT" -> p.dept().equals(value);
                case "LABEL" -> p.label().equals(value);
                case "HIRED_AFTER" -> p.hireDate().isEmpty() ? matchBlank : p.hireDate().compareTo(value) > 0;
                default -> throw new IllegalArgumentException("Unknown lottery match " + match);
            };
        }
    }
    record Settings(boolean requireSignIn, boolean oneWinEach, List<Rule> rules) {}

    static long weight(Person person, Prize prize, Settings settings) {
        if (!person.drawable() || person.weight() <= 0 || (settings.requireSignIn() && !person.signed())) return 0;
        if (!prize.pool().isEmpty() && !prize.pool().contains(person.id())) return 0;
        long weight = person.weight() * 1000L;
        for (Rule rule : settings.rules()) {
            if (!rule.applies(person)) continue;
            switch (rule.effect()) {
                case "ONLY_PRIZES" -> { if (!rule.prizes().contains(prize.code())) return 0; }
                case "EXCLUDE_PRIZES" -> { if (rule.prizes().contains(prize.code())) return 0; }
                case "WEIGHT" -> {
                    if (rule.prizes().isEmpty() || rule.prizes().contains(prize.code())) weight = Math.min(WEIGHT_CAP, weight * rule.percent() / 100);
                }
                default -> throw new IllegalArgumentException("Unknown lottery effect " + rule.effect());
            }
        }
        return weight;
    }

    /**
     * wonByPrize contains current winners and people whose win of that prize was voided.
     * A person reserved for another prize that still has places is held back from this one.
     */
    static Map<String,Long> eligible(Prize prize, List<Prize> prizes, Collection<Person> people, Settings settings,
                                     Set<String> winners, Set<String> blockedForPrize) {
        Set<String> held = new HashSet<>();
        if (settings.oneWinEach()) for (Prize other : prizes)
            if (!other.id().equals(prize.id()) && other.remaining() > 0) held.addAll(other.reserved());
        held.removeAll(prize.reserved());
        Map<String,Long> result = new LinkedHashMap<>();
        for (Person person : people) {
            if (held.contains(person.id()) || blockedForPrize.contains(person.id())) continue;
            if (settings.oneWinEach() && winners.contains(person.id())) continue;
            long weight = weight(person, prize, settings);
            if (weight > 0) result.put(person.id(), weight);
        }
        return result;
    }

    /** Reserved people first, then weighted selection without replacement. The order shown is shuffled. */
    static List<String> choose(Map<String,Long> eligible, List<String> reserved, int count, RandomGenerator random) {
        Map<String,Long> left = new LinkedHashMap<>(eligible);
        List<String> result = new ArrayList<>();
        for (String id : reserved) if (result.size() < count && left.remove(id) != null) result.add(id);
        long total = 0;
        for (long weight : left.values()) total += weight;
        while (result.size() < count && !left.isEmpty()) {
            long point = random.nextLong(total);
            String chosen = null;
            for (var entry : left.entrySet()) {
                point -= entry.getValue();
                if (point < 0) { chosen = entry.getKey(); break; }
            }
            total -= left.remove(chosen);
            result.add(chosen);
        }
        for (int i = result.size() - 1; i > 0; i--) Collections.swap(result, i, random.nextInt(i + 1));
        return result;
    }
}
