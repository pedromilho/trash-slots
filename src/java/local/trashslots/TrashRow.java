package local.trashslots;

import com.hypixel.hytale.codec.KeyedCodec;
import com.hypixel.hytale.codec.codecs.array.ArrayCodec;
import com.hypixel.hytale.server.core.Message;
import com.hypixel.hytale.server.core.inventory.InventoryComponent;
import com.hypixel.hytale.server.core.inventory.ItemStack;
import com.hypixel.hytale.server.core.inventory.container.ItemContainer;
import com.hypixel.hytale.server.core.inventory.container.filter.FilterActionType;
import com.hypixel.hytale.server.core.inventory.container.filter.SlotFilter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

final class TrashRow {
    static final short FIRST_FILTER = InventoryComponent.DEFAULT_STORAGE_CAPACITY;
    static final short SECOND_FILTER = FIRST_FILTER + 1;
    static final short TRASH_ALL = FIRST_FILTER + 2;
    static final short RESTORE = FIRST_FILTER + 3;
    static final short TRASH = FIRST_FILTER + 4;

    private static final String FILTER_ITEM = "TrashSlots_Filter";
    private static final String TRASH_ALL_ITEM = "TrashSlots_TrashAll";
    private static final String RESTORE_ITEM = "TrashSlots_Restore";
    private static final String TRASH_ITEM = "TrashSlots_Trash";
    private static final String BUFFER_ITEM = "TrashSlots_Buffer";
    private static final KeyedCodec<ItemStack[]> BUFFER_CONTENTS = new KeyedCodec<>(
            "TrashSlotsPending", new ArrayCodec<>(ItemStack.CODEC, ItemStack[]::new));
    static final List<String> MARKER_IDS = List.of(FILTER_ITEM, TRASH_ALL_ITEM, RESTORE_ITEM, TRASH_ITEM, BUFFER_ITEM);
    private static final SlotFilter DENY_ADD = (action, inventory, slot, stack) -> false;

    private final ItemStack[] filters = new ItemStack[2];
    private final ArrayDeque<ItemStack> lastDiscard = new ArrayDeque<>();
    private Thread transferThread;
    private final SlotFilter manualTrashTransfer = (action, inventory, slot, stack) ->
            Thread.currentThread() == transferThread;
    private ItemContainer active;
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

    boolean isActive(ItemContainer inventory) {
        return active == inventory;
    }

    Map<Integer, ItemStack> display() {
        return display;
    }

    void activate(ItemContainer inventory) {
        active = inventory;
        // Older saves can still contain the queued stacks under the previous asset ID.
        var savedTrash = inventory.getItemStack(TRASH);
        if (!ItemStack.isEmpty(savedTrash) && savedTrash.getItemId().endsWith("_" + BUFFER_ITEM)) {
            var pending = savedTrash.getFromMetadataOrNull(BUFFER_CONTENTS);
            if (pending != null) inventory.setItemStackForSlot(TRASH, encodeBuffer(List.of(pending)), false);
        }
        for (short slot = FIRST_FILTER; slot < TRASH; slot++) {
            inventory.setSlotFilter(FilterActionType.ADD, slot, DENY_ADD);
        }
        inventory.setSlotFilter(FilterActionType.ADD, TRASH, manualTrashTransfer);
        inventory.setSlotFilter(FilterActionType.REMOVE, TRASH, manualTrashTransfer);
        inventory.setSlotFilter(FilterActionType.DROP, TRASH, DENY_ADD);
        updateDisplay();
    }

    void deactivate() {
        if (active != null) {
            for (short slot = FIRST_FILTER; slot <= TRASH && slot < active.getCapacity(); slot++) {
                active.setSlotFilter(FilterActionType.ADD, slot, null);
            }
            if (active.getCapacity() > TRASH) {
                active.setSlotFilter(FilterActionType.REMOVE, TRASH, null);
                active.setSlotFilter(FilterActionType.DROP, TRASH, null);
            }
        }
        active = null;
        display = Map.of();
    }

    void setFilter(int slot, ItemStack stack) {
        filters[slot - FIRST_FILTER] = ItemStack.isEmpty(stack) ? null : stack.withQuantity(1);
        updateDisplay();
    }

    void quickAction(int slot, ItemContainer hotbar, Consumer<Message> message) {
        switch (slot) {
            case FIRST_FILTER, SECOND_FILTER -> setFilter(slot, null);
            case TRASH_ALL -> trashAll(hotbar);
            case RESTORE -> restore(message);
            default -> { }
        }
    }

    void deposit(ItemContainer source, short slot, int requested, Consumer<Message> message) {
        var stack = source.getItemStack(slot);
        if (ItemStack.isEmpty(stack) || requested <= 0 || isMarker(stack)) return;
        var current = active.getItemStack(TRASH);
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
        var pending = readBuffer(active.getItemStack(TRASH));
        if (pending.isEmpty() || !writeBuffer(ItemStack.EMPTY)) return;
        lastDiscard.clear();
        lastDiscard.addAll(pending);
    }

    private void trashAll(ItemContainer hotbar) {
        var first = filters[0];
        var second = filters[1];
        if (ItemStack.isEmpty(first) && ItemStack.isEmpty(second)) return;

        var removed = new ArrayList<ItemStack>();
        discardMatches(active, Math.min(FIRST_FILTER, active.getCapacity()), first, second, removed);
        if (hotbar != null) discardMatches(hotbar, hotbar.getCapacity(), first, second, removed);
        if (!removed.isEmpty()) {
            lastDiscard.clear();
            lastDiscard.addAll(removed);
        }
    }

    private static void discardMatches(ItemContainer inventory, int endSlot, ItemStack first, ItemStack second,
                                       List<ItemStack> removed) {
        for (short slot = 0; slot < endSlot; slot++) {
            var stack = inventory.getItemStack(slot);
            if (ItemStack.isEmpty(stack) || isMarker(stack) || !matches(stack, first, second)) continue;
            var result = remove(inventory, slot, stack, stack.getQuantity());
            if (!ItemStack.isEmpty(result)) removed.add(result);
        }
    }

    void restore(Consumer<Message> message) {
        if (!ItemStack.isEmpty(active.getItemStack(TRASH))) {
            message.accept(Message.translation("server.trashSlots.trashOccupied"));
            return;
        }
        var restored = lastDiscard.peekLast();
        if (ItemStack.isEmpty(restored)) {
            message.accept(Message.translation("server.trashSlots.nothingToRestore"));
            return;
        }
        if (active.setItemStackForSlot(TRASH, restored, false).succeeded()) {
            lastDiscard.removeLast();
        }
    }

    void takeFromTrash(ItemContainer destination, short slot, int requested) {
        var stack = active.getItemStack(TRASH);
        if (ItemStack.isEmpty(stack) || requested <= 0) return;
        var target = destination.getItemStack(slot);
        if (!isBuffer(stack.getItemId())) {
            if (ItemStack.isEmpty(target) || target.isStackableWith(stack)) {
                transfer(active, TRASH, destination, slot, Math.min(stack.getQuantity(), requested));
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
        // Store the queue in the same inventory save as regular items.
        return new ItemStack(BUFFER_ITEM, 1).withMetadata(BUFFER_CONTENTS, pending.toArray(ItemStack[]::new));
    }

    private boolean writeBuffer(ItemStack buffer) {
        if (!active.setItemStackForSlot(TRASH, buffer, false).succeeded()) return false;
        updateDisplay();
        return true;
    }

    private boolean transfer(ItemContainer from, short source, ItemContainer to, short destination, int amount) {
        transferThread = Thread.currentThread();
        try {
            return from.moveItemStackFromSlotToSlot(source, amount, to, destination, true).succeeded();
        } finally {
            transferThread = null;
        }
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
        var pending = readBuffer(active.getItemStack(TRASH));
        display = Map.of(
                (int) FIRST_FILTER, filters[0] == null ? new ItemStack(FILTER_ITEM, 1) : filters[0],
                (int) SECOND_FILTER, filters[1] == null ? new ItemStack(FILTER_ITEM, 1) : filters[1],
                (int) TRASH_ALL, new ItemStack(TRASH_ALL_ITEM, 1),
                (int) RESTORE, new ItemStack(RESTORE_ITEM, 1),
                (int) TRASH, pending.isEmpty() ? trashIcon() : pending.getLast());
    }
}
