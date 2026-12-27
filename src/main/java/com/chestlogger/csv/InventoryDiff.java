package com.chestlogger.csv;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public final class InventoryDiff {
    private InventoryDiff() { }

    public record Change<T>(T item, int delta) { }

    public static <T> List<Change<T>> between(Map<T, Integer> before, Map<T, Integer> after) {
        if (before == after) return List.of();
        List<Change<T>> changes = new ArrayList<>();
        // Keep the original key and order for existing items, then append additions in after order.
        before.forEach((key, count) -> {
            int delta = after.getOrDefault(key, 0) - count;
            if (delta != 0) changes.add(new Change<>(key, delta));
        });
        after.forEach((key, count) -> {
            if (count != 0 && !before.containsKey(key)) changes.add(new Change<>(key, count));
        });
        return changes;
    }
}
