package com.chestlogger;

import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponents;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.server.network.Filterable;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemStackTemplate;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.WrittenBookContent;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.RandomizableContainerBlockEntity;

import java.io.IOException;
import java.util.List;

public final class SnapshotNameGameTests {
    @GameTest
    public void bookTitleAndIdenticalCustomNameHaveDistinctEvidence(GameTestHelper helper) throws IOException {
        var pos = new BlockPos(1, 1, 1);
        helper.setBlock(pos, Blocks.CHEST);
        var chest = helper.getBlockEntity(pos, RandomizableContainerBlockEntity.class);
        var storage = Storage.block(chest);
        var book = new ItemStack(Items.WRITTEN_BOOK);
        book.set(DataComponents.WRITTEN_BOOK_CONTENT,
                new WrittenBookContent(Filterable.passThrough("Ledger"), "Author", 0, List.of(), true));
        chest.setItem(0, book);
        var titled = storage.contents();
        var saved = titled.keySet().iterator().next().stack();
        helper.assertTrue(saved.get(DataComponents.CUSTOM_NAME) == null
                        && saved.getHoverName().getString().equals("Ledger"),
                "The displayed title must not introduce a custom name");

        chest.getItem(0).set(DataComponents.CUSTOM_NAME, Component.literal("Ledger"));
        var renamed = storage.contents();
        helper.assertTrue(!titled.equals(renamed), "An explicit name distinguishes otherwise identical books");
        int start = ContainerGameTests.allRecords(helper).size();
        ChestLoggerCsv.auditChanges(null, storage, titled, renamed, "STORAGE_");
        var records = ContainerGameTests.allRecords(helper);
        var rows = records.subList(start, records.size());
        helper.assertTrue(rows.stream().anyMatch(row -> row.get("action").equals("STORAGE_REMOVE")
                        && row.get("item_data").contains("minecraft:written_book_content")
                        && !row.get("item_data").contains("minecraft:custom_name")),
                "The original book evidence contains its written content alone");
        helper.assertTrue(rows.stream().anyMatch(row -> row.get("action").equals("STORAGE_ADD")
                        && row.get("item_data").contains("minecraft:custom_name")),
                "The renamed book evidence includes its explicit name");
        helper.succeed();
    }

    @GameTest
    public void translatedArgumentsAndHoverTextAreDetached(GameTestHelper helper) {
        var argument = Component.literal("diamond");
        var hover = Component.literal("description");
        var stack = new ItemStack(Items.DIAMOND, 2);
        stack.set(DataComponents.CUSTOM_NAME, name(argument, hover));
        var slots = List.of(stack);
        var cache = new InventorySnapshot.Cache();
        var before = cache.contents(slots);
        var original = before.keySet().iterator().next();
        var expected = name(Component.literal("diamond"), Component.literal("description"));
        helper.assertTrue(cache.contents(slots) == before, "A detached name still matches the original");

        argument.append(" edited");
        var edited = cache.contents(slots);
        helper.assertTrue(!edited.equals(before) && edited.equals(InventorySnapshot.contents(slots)),
                "An in-place translation argument edit invalidates an unchanged stack");
        hover.append(" edited");
        var changedHover = cache.contents(slots);
        helper.assertTrue(!changedHover.equals(edited) && changedHover.equals(InventorySnapshot.contents(slots)),
                "An in-place hover text edit also invalidates the stack");

        var exported = original.stack().get(DataComponents.CUSTOM_NAME);
        var args = ((TranslatableContents) exported.getContents()).getArgs();
        ((MutableComponent) args[0]).append(" exported");
        args[1] = 9;
        var tooltip = (HoverEvent.ShowText) exported.getStyle().getHoverEvent();
        ((MutableComponent) tooltip.value()).append(" exported");
        helper.assertTrue(expected.equals(original.stack().get(DataComponents.CUSTOM_NAME))
                        && before.getOrDefault(new InventorySnapshot.ItemKey(original.stack()), 0) == 2,
                "Live and exported edits leave historical text, arguments, hover and key lookups intact");
        helper.succeed();
    }

    @GameTest
    public void hoverItemNamesAreDetachedWithoutChangingOtherComponents(GameTestHelper helper) {
        var label = Component.literal("original");
        var patch = DataComponentPatch.builder().set(DataComponents.CUSTOM_NAME, label)
                .set(DataComponents.MAX_STACK_SIZE, 16).remove(DataComponents.ITEM_NAME).build();
        var shown = new ItemStackTemplate(Items.DIAMOND, patch).withCount(3);
        var item = new ItemStack(Items.EMERALD, 2);
        item.set(DataComponents.CUSTOM_NAME, Component.literal("Trade").withStyle(
                style -> style.withHoverEvent(new HoverEvent.ShowItem(shown))));
        var cache = new InventorySnapshot.Cache();
        var slots = List.of(item);
        var before = cache.contents(slots);
        var key = before.keySet().iterator().next();
        helper.assertTrue(cache.contents(slots) == before, "Unchanged tooltip still reuses the cache");
        label.append(" changed");
        var after = cache.contents(slots);
        var hover = (HoverEvent.ShowItem) key.stack().get(DataComponents.CUSTOM_NAME).getStyle().getHoverEvent();
        helper.assertTrue(!after.equals(before) && after.equals(InventorySnapshot.contents(slots))
                        && hover.item().get(DataComponents.CUSTOM_NAME).getString().equals("original")
                        && hover.item().count() == 3 && hover.item().get(DataComponents.MAX_STACK_SIZE) == 16
                        && hover.item().get(DataComponents.ITEM_NAME) == null,
                "A nested item name edit preserves historical text, count, overrides and removals");
        helper.succeed();
    }

    private static Component name(Component argument, Component hover) {
        return Component.translatableWithFallback("chestlogger.test.name", "%s x %s", argument, 2)
                .withStyle(style -> style.withBold(true).withHoverEvent(new HoverEvent.ShowText(hover)));
    }
}
