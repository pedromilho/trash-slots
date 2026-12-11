package local.trashslots;

import com.hypixel.hytale.codec.KeyedCodec;
import com.hypixel.hytale.codec.codecs.array.ArrayCodec;
import com.hypixel.hytale.server.core.Message;
import com.hypixel.hytale.server.core.inventory.InventoryComponent;
import com.hypixel.hytale.server.core.inventory.ItemStack;
import com.hypixel.hytale.server.core.inventory.container.ItemContainer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

final class TrashRow {
    static final short FIRST_FILTER = 0;
    static final short SECOND_FILTER = FIRST_FILTER + 1;
    static final short TRASH_ALL = FIRST_FILTER + 2;
    static final short RESTORE = FIRST_FILTER + 3;
    static final short TRASH = FIRST_FILTER + 4;
    static final int SLOT_COUNT = 5;
    private static final short CONTENT_SLOT = 0;
    private static final short LEGACY_FIRST_SLOT = InventoryComponent.DEFAULT_STORAGE_CAPACITY;
    private static final short LEGACY_TRASH_SLOT = LEGACY_FIRST_SLOT + TRASH;

    private static final String FILTER_ITEM = "TrashSlots_Filter";
    private static final String TRASH_ALL_ITEM = "TrashSlots_TrashAll";
    private static final String RESTORE_ITEM = "TrashSlots_Restore";
    private static final String TRASH_ITEM = "TrashSlots_Trash";
    private static final String BUFFER_ITEM = "TrashSlots_Buffer";
    private static final KeyedCodec<ItemStack[]> BUFFER_CONTENTS = new KeyedCodec<>(
            "TrashSlotsPending", new ArrayCodec<>(ItemStack.CODEC, ItemStack[]::new));
    static final List<String> MARKER_IDS = List.of(FILTER_ITEM, TRASH_ALL_ITEM, RESTORE_ITEM, TRASH_ITEM, BUFFER_ITEM);
    private final ItemStack[] filters = new ItemStack[2];
    private final ArrayDeque<ItemStack> lastDiscard = new ArrayDeque<>();
    private TrashContents contents;
    private volatile boolean customPage;
    private volatile boolean dismissalPending;
    private volatile int storageCapacity;
    private volatile Map<Integer, ItemStack> display = Map.of();

    static boolean isMarker(ItemStack stack) {
        return isMarkerId(stack.getItemId());
    }

    static boolean isMarkerId(String id) {
        return id != null && MARKER_IDS.contains(id);
    }

    static boolean isBuffer(String id) {
        return BUFFER_ITEM.equals(id);
    }

    static ItemStack trashIcon() {
        return new ItemStack(TRASH_ITEM, 1);
    }

    static boolean isFilter(int slot) {
        return slot == FIRST_FILTER || slot == SECOND_FILTER;
    }

    boolean isActive(TrashContents current) {
        return contents != null && contents == current;
    }

    Map<Integer, ItemStack> display() {
        return display;
    }

    void activate(TrashContents contents, int storageCapacity, boolean customPage) {
        this.contents = contents;
        this.storageCapacity = storageCapacity;
        setCustomPage(customPage);
        updateDisplay();
    }

    void deactivate() {
        display = Map.of();
        contents = null;
    }

    int storageCapacity() {
        return storageCapacity;
    }

    void setStorageCapacity(int storageCapacity) {
        this.storageCapacity = storageCapacity;
    }

    boolean isCustomPage() {
        return customPage;
    }

    boolean setCustomPage(boolean customPage) {
        dismissalPending = false;
        if (this.customPage == customPage) return false;
        this.customPage = customPage;
        return true;
    }

    void requestDismissalCheck() {
        if (customPage) dismissalPending = true;
    }

    boolean isDismissalPending() {
        return dismissalPending;
    }

    static void migrateLegacyStorage(InventoryComponent.Storage storage, TrashContents contents) {
        var inventory = storage.getInventory();
        if (inventory.getCapacity() <= LEGACY_TRASH_SLOT) return;

        var savedTrash = inventory.getItemStack(LEGACY_TRASH_SLOT);
        if (!ItemStack.isEmpty(savedTrash) && (isBuffer(savedTrash.getItemId())
                || savedTrash.getItemId().endsWith("_" + BUFFER_ITEM))) {
            var pending = savedTrash.getFromMetadataOrNull(BUFFER_CONTENTS);
            var destination = contents.inventory();
            if (pending != null && ItemStack.isEmpty(destination.getItemStack(CONTENT_SLOT))
                    && destination.setItemStackForSlot(CONTENT_SLOT, encodeBuffer(List.of(pending)), false).succeeded()
                    && !inventory.setItemStackForSlot(LEGACY_TRASH_SLOT, ItemStack.EMPTY, false).succeeded()) {
                destination.setItemStackForSlot(CONTENT_SLOT, ItemStack.EMPTY, false);
            }
        }

        // Only remove the exact old expansion, and leave regular items in place.
        if (inventory.getCapacity() != LEGACY_TRASH_SLOT + 1) return;
        for (short slot = LEGACY_FIRST_SLOT; slot <= LEGACY_TRASH_SLOT; slot++) {
            if (!ItemStack.isEmpty(inventory.getItemStack(slot))) return;
        }
        storage.ensureCapacity(LEGACY_FIRST_SLOT, new ArrayList<>());
    }

    void setFilter(int slot, ItemStack stack) {
        filters[slot - FIRST_FILTER] = ItemStack.isEmpty(stack) ? null : stack.withQuantity(1);
        updateDisplay();
    }

    void quickAction(int slot, ItemContainer storage, ItemContainer hotbar, Consumer<Message> message) {
        switch (slot) {
            case FIRST_FILTER, SECOND_FILTER -> setFilter(slot, null);
            case TRASH_ALL -> trashAll(storage, hotbar);
            case RESTORE -> restore(message);
            default -> { }
        }
    }

    void deposit(ItemContainer source, short slot, int requested, Consumer<Message> message) {
        var stack = source.getItemStack(slot);
        if (ItemStack.isEmpty(stack) || requested <= 0 || isMarker(stack)) return;
        var current = contents.inventory().getItemStack(CONTENT_SLOT);
        // Previously restored items occupy the same slot and must remain available to claim.
        if (!ItemStack.isEmpty(current) && !isBuffer(current.getItemId())) {
            message.accept(Message.translation("server.trashSlots.trashOccupied"));
            return;
        }
        var pending = new ArrayList<>(readBuffer(current));
        int amount = Math.min(stack.getQuantity(), requested);
        if (!pending.isEmpty() && pending.getLast().isStackableWith(stack)) {
            var last = pending.getLast();
            int room = Math.max(0, stack.getItem().getMaxStack() - last.getQuantity());
            int merged = Math.min(amount, room);
            if (merged > 0) pending.set(pending.size() - 1, last.withQuantity(last.getQuantity() + merged));
            if (amount > merged) pending.add(stack.withQuantity(amount - merged));
        } else {
            pending.add(stack.withQuantity(amount));
        }

        var buffer = encodeBuffer(pending);
        if (!ItemStack.isEmpty(remove(source, slot, stack, amount)) && !writeBuffer(buffer)) {
            source.setItemStackForSlot(slot, stack, false);
        }
    }

    void closeInventory() {
        var pending = readBuffer(contents.inventory().getItemStack(CONTENT_SLOT));
        if (pending.isEmpty() || !writeBuffer(ItemStack.EMPTY)) return;
        lastDiscard.clear();
        lastDiscard.addAll(pending);
    }

    private void trashAll(ItemContainer storage, ItemContainer hotbar) {
        var first = filters[0];
        var second = filters[1];
        if (ItemStack.isEmpty(first) && ItemStack.isEmpty(second)) return;

        var removed = new ArrayList<ItemStack>();
        discardMatches(storage, first, second, removed);
        if (hotbar != null) discardMatches(hotbar, first, second, removed);
        if (!removed.isEmpty()) {
            lastDiscard.clear();
            lastDiscard.addAll(removed);
        }
    }

    private static void discardMatches(ItemContainer inventory, ItemStack first, ItemStack second,
                                       List<ItemStack> removed) {
        for (short slot = 0; slot < inventory.getCapacity(); slot++) {
            var stack = inventory.getItemStack(slot);
            if (ItemStack.isEmpty(stack) || isMarker(stack) || !matches(stack, first, second)) continue;
            var result = remove(inventory, slot, stack, stack.getQuantity());
            if (!ItemStack.isEmpty(result)) removed.add(result);
        }
    }

    void restore(Consumer<Message> message) {
        if (!ItemStack.isEmpty(contents.inventory().getItemStack(CONTENT_SLOT))) {
            message.accept(Message.translation("server.trashSlots.trashOccupied"));
            return;
        }
        var restored = lastDiscard.peekLast();
        if (ItemStack.isEmpty(restored)) {
            message.accept(Message.translation("server.trashSlots.nothingToRestore"));
            return;
        }
        if (writeBuffer(restored)) {
            lastDiscard.removeLast();
        }
    }

    void takeFromTrash(ItemContainer destination, short slot, int requested) {
        var trash = contents.inventory();
        var stack = trash.getItemStack(CONTENT_SLOT);
        if (ItemStack.isEmpty(stack) || requested <= 0) return;
        var target = destination.getItemStack(slot);
        if (!isBuffer(stack.getItemId())) {
            if (ItemStack.isEmpty(target) || target.isStackableWith(stack)) {
                if (trash.moveItemStackFromSlotToSlot(CONTENT_SLOT, Math.min(stack.getQuantity(), requested),
                        destination, slot, true).succeeded()) {
                    updateDisplay();
                }
            }
            return;
        }

        var pending = new ArrayList<>(readBuffer(stack));
        if (pending.isEmpty()) return;
        var last = pending.getLast();
        if (!ItemStack.isEmpty(target) && !target.isStackableWith(last)) return;
        int amount = Math.min(last.getQuantity(), requested);
        if (amount == last.getQuantity()) pending.removeLast();
        else pending.set(pending.size() - 1, last.withQuantity(last.getQuantity() - amount));

        var buffer = encodeBuffer(pending);
        var added = destination.addItemStackToSlot(slot, last.withQuantity(amount), true, true);
        if (added.succeeded() && (!ItemStack.isEmpty(added.getRemainder()) || !writeBuffer(buffer))) {
            destination.setItemStackForSlot(slot, ItemStack.isEmpty(target) ? ItemStack.EMPTY : target, false);
        }
    }

    private static List<ItemStack> readBuffer(ItemStack stack) {
        if (ItemStack.isEmpty(stack) || !isBuffer(stack.getItemId())) return List.of();
        var contents = stack.getFromMetadataOrNull(BUFFER_CONTENTS);
        return contents == null ? List.of() : List.of(contents);
    }

    private static ItemStack encodeBuffer(List<ItemStack> pending) {
        if (pending.isEmpty()) return ItemStack.EMPTY;
        return new ItemStack(BUFFER_ITEM, 1).withMetadata(BUFFER_CONTENTS, pending.toArray(ItemStack[]::new));
    }

    private boolean writeBuffer(ItemStack buffer) {
        if (!contents.inventory().setItemStackForSlot(CONTENT_SLOT, buffer, false).succeeded()) return false;
        updateDisplay();
        return true;
    }

    private static boolean matches(ItemStack candidate, ItemStack first, ItemStack second) {
        String id = candidate.getItemId();
        return (!ItemStack.isEmpty(first) && id.equals(first.getItemId()))
                || (!ItemStack.isEmpty(second) && id.equals(second.getItemId()));
    }

    private static ItemStack remove(ItemContainer inventory, short slot, ItemStack expected, int amount) {
        var transaction = inventory.removeItemStackFromSlot(slot, expected, amount, true, true);
        return transaction.succeeded() ? transaction.getOutput() : null;
    }

    private void updateDisplay() {
        var current = contents.inventory().getItemStack(CONTENT_SLOT);
        var pending = readBuffer(current);
        var preview = !pending.isEmpty() ? pending.getLast() : current;
        if (ItemStack.isEmpty(preview) || isBuffer(preview.getItemId())) preview = trashIcon();
        display = Map.of(
                (int) FIRST_FILTER, filters[0] == null ? new ItemStack(FILTER_ITEM, 1) : filters[0],
                (int) SECOND_FILTER, filters[1] == null ? new ItemStack(FILTER_ITEM, 1) : filters[1],
                (int) TRASH_ALL, new ItemStack(TRASH_ALL_ITEM, 1),
                (int) RESTORE, new ItemStack(RESTORE_ITEM, 1),
                (int) TRASH, preview);
    }
}
