package local.trashslots;

import com.hypixel.hytale.codec.ExtraInfo;
import com.hypixel.hytale.component.ComponentType;
import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.protocol.InventorySection;
import com.hypixel.hytale.protocol.ItemWithAllMetadata;
import com.hypixel.hytale.protocol.Packet;
import com.hypixel.hytale.protocol.SmartMoveType;
import com.hypixel.hytale.protocol.ToServerPacket;
import com.hypixel.hytale.protocol.packets.interface_.CustomPage;
import com.hypixel.hytale.protocol.packets.interface_.CustomPageEvent;
import com.hypixel.hytale.protocol.packets.interface_.CustomPageEventType;
import com.hypixel.hytale.protocol.packets.interface_.DismissServersidePage;
import com.hypixel.hytale.protocol.packets.interface_.InitServersideUICommand;
import com.hypixel.hytale.protocol.packets.interface_.Page;
import com.hypixel.hytale.protocol.packets.interface_.SetPage;
import com.hypixel.hytale.protocol.packets.interface_.UpdateServersideUIPage;
import com.hypixel.hytale.protocol.packets.inventory.DropCreativeItem;
import com.hypixel.hytale.protocol.packets.inventory.DropItemStack;
import com.hypixel.hytale.protocol.packets.inventory.MoveItemStack;
import com.hypixel.hytale.protocol.packets.inventory.SetCreativeItem;
import com.hypixel.hytale.protocol.packets.inventory.SmartGiveCreativeItem;
import com.hypixel.hytale.protocol.packets.inventory.SmartMoveItemStack;
import com.hypixel.hytale.protocol.packets.inventory.UpdatePlayerInventory;
import com.hypixel.hytale.protocol.packets.window.CloseWindow;
import com.hypixel.hytale.server.core.Message;
import com.hypixel.hytale.server.core.asset.type.item.config.Item;
import com.hypixel.hytale.server.core.asset.type.item.config.metadata.ItemDisplayMetadata;
import com.hypixel.hytale.server.core.entity.entities.Player;
import com.hypixel.hytale.server.core.event.events.player.PlayerDisconnectEvent;
import com.hypixel.hytale.server.core.event.events.player.PlayerReadyEvent;
import com.hypixel.hytale.server.core.inventory.InventoryComponent;
import com.hypixel.hytale.server.core.inventory.ItemStack;
import com.hypixel.hytale.server.core.inventory.container.ItemContainer;
import com.hypixel.hytale.server.core.io.adapter.PacketAdapters;
import com.hypixel.hytale.server.core.io.adapter.PacketFilter;
import com.hypixel.hytale.server.core.io.adapter.PlayerPacketWatcher;
import com.hypixel.hytale.server.core.io.handlers.GenericPacketHandler;
import com.hypixel.hytale.server.core.io.handlers.game.GamePacketHandler;
import com.hypixel.hytale.server.core.modules.entity.component.PreventInventoryAccess;
import com.hypixel.hytale.server.core.plugin.JavaPlugin;
import com.hypixel.hytale.server.core.plugin.JavaPluginInit;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import org.bson.BsonDocument;

public final class TrashSlotsPlugin extends JavaPlugin {
    private static final int STORAGE = InventoryComponent.STORAGE_SECTION_ID;
    private static final int PLAYER_INVENTORY_WINDOW = 0;
    private static final String CLICK_INSTRUCTION = "Use SHIFT+ LEFT CLICK";
    private static final int[] HANDLED = {MoveItemStack.PACKET_ID, SmartMoveItemStack.PACKET_ID,
            DropItemStack.PACKET_ID, CloseWindow.PACKET_ID, SetCreativeItem.PACKET_ID,
            SmartGiveCreativeItem.PACKET_ID, DropCreativeItem.PACKET_ID, CustomPageEvent.PACKET_ID,
            DismissServersidePage.PACKET_ID};

    private final Map<UUID, TrashRow> rows = new ConcurrentHashMap<>();
    private final Map<PlayerRef, Map<Integer, HandlerHook>> connections = new ConcurrentHashMap<>();
    private PacketFilter outbound;
    private Field packetHandlers;
    private ComponentType<EntityStore, TrashContents> contentsType;

    public TrashSlotsPlugin(JavaPluginInit init) {
        super(init);
    }

    @Override
    protected void setup() {
        try {
            // On 0.7.7 the native transport can dispatch directly to this table.
            packetHandlers = GenericPacketHandler.class.getDeclaredField("handlers");
            packetHandlers.setAccessible(true);
        } catch (ReflectiveOperationException | RuntimeException error) {
            throw new IllegalStateException("TrashSlots requires Hytale 0.7.7 inventory handlers", error);
        }
        contentsType = getEntityStoreRegistry().registerComponent(TrashContents.class, "TrashSlotsContents", TrashContents.CODEC);
        outbound = PacketAdapters.registerOutbound((PlayerPacketWatcher) this::handleOutbound);
        getEventRegistry().registerGlobal(PlayerReadyEvent.class, event -> onReady(event.getPlayerRef()));
        getEventRegistry().registerGlobal(PlayerDisconnectEvent.class, event -> detach(event.getPlayerRef()));
    }

    @Override
    protected void start() {
        for (String id : TrashRow.MARKER_IDS) {
            if (Item.getAssetMap().getAsset(id) == null) {
                throw new IllegalStateException("Missing TrashSlots item asset " + id);
            }
        }
        getLogger().atInfo().log("TrashSlots item assets loaded");
    }

    @Override
    protected void shutdown() {
        if (outbound != null) PacketAdapters.deregisterOutbound(outbound);
        connections.keySet().forEach(this::detach);
        rows.values().forEach(TrashRow::deactivate);
        rows.clear();
    }

    private void onReady(Ref<EntityStore> ref) {
        var store = ref.getStore();
        store.getExternalData().getWorld().execute(() -> {
            if (!ref.isValid()) return;
            var player = store.getComponent(ref, PlayerRef.getComponentType());
            var storage = store.getComponent(ref, InventoryComponent.Storage.getComponentType());
            if (player == null || storage == null) return;

            var row = rows.computeIfAbsent(player.getUuid(), ignored -> new TrashRow());
            row.deactivate();
            if (!adapt(player)) return;

            var contents = store.getComponent(ref, contentsType);
            if (contents == null) {
                contents = store.ensureAndGetComponent(ref, contentsType);
                TrashRow.migrateLegacyStorage(storage, contents);
            }
            row.activate(contents, storage.getInventory().getCapacity(), hasCustomPage(ref, store));
            storage.markDirty();
        });
    }

    private boolean adapt(PlayerRef player) {
        if (connections.containsKey(player)) return true;
        if (!(player.getPacketHandler() instanceof GamePacketHandler handler)) return false;
        try {
            var nativeHandlers = handlers(handler);
            var hooks = new HashMap<Integer, HandlerHook>();
            for (int id : HANDLED) {
                var original = nativeHandlers[id];
                if (original == null) return false;
                Consumer<ToServerPacket> replacement = packet -> {
                    if (handle(player, packet)) return;
                    original.accept(packet);
                    if (packet instanceof CustomPageEvent event && event.type == CustomPageEventType.Dismiss
                            || packet instanceof DismissServersidePage) {
                        refreshAfterPageDismiss(player);
                    }
                };
                hooks.put(id, new HandlerHook(original, replacement));
            }
            hooks.forEach((id, hook) -> handler.registerHandler(id, hook.replacement()));
            connections.put(player, hooks);
            return true;
        } catch (IllegalAccessException error) {
            getLogger().atWarning().withCause(error).log("Could not attach TrashSlots inventory controls");
            return false;
        }
    }

    private void detach(PlayerRef player) {
        var hooks = connections.remove(player);
        if (hooks == null || !(player.getPacketHandler() instanceof GamePacketHandler handler)) return;
        try {
            var nativeHandlers = handlers(handler);
            hooks.forEach((id, hook) -> {
                if (nativeHandlers[id] == hook.replacement()) handler.registerHandler(id, hook.original());
            });
        } catch (IllegalAccessException error) {
            getLogger().atWarning().withCause(error).log("Could not detach TrashSlots inventory controls");
        }
    }

    @SuppressWarnings("unchecked")
    private Consumer<ToServerPacket>[] handlers(GamePacketHandler handler) throws IllegalAccessException {
        return (Consumer<ToServerPacket>[]) packetHandlers.get(handler);
    }

    private boolean handle(PlayerRef player, ToServerPacket packet) {
        var row = rows.get(player.getUuid());
        if (row == null || row.display().isEmpty()) return false;
        if (packet instanceof CloseWindow close) {
            if (close.id == PLAYER_INVENTORY_WINDOW) {
                runOnWorld(player, row, (storage, store) -> {
                    if (store.getComponent(player.getReference(), PreventInventoryAccess.getComponentType()) != null) return;
                    row.closeInventory();
                    storage.markDirty();
                });
            }
            return false;
        }
        int capacity = row.storageCapacity();
        if (packet instanceof MoveItemStack move) {
            int fromControl = controlSlot(move.fromSectionId, move.fromSlotId, capacity);
            int toControl = controlSlot(move.toSectionId, move.toSlotId, capacity);
            if (fromControl < 0 && toControl < 0) return false;
            runOnNativeInventory(player, row, capacity,
                    (storage, store) -> move(player, row, move, fromControl, toControl, storage, store));
            return true;
        }
        if (packet instanceof SmartMoveItemStack move) {
            int control = controlSlot(move.fromSectionId, move.fromSlotId, capacity);
            if (control < 0) return false;
            runOnNativeInventory(player, row, capacity, (storage, store) -> {
                if (move.moveType == SmartMoveType.PutInHotbarOrWindow
                        || move.moveType == SmartMoveType.PutInHotbarOrBackpack) {
                    var hotbar = store.getComponent(player.getReference(), InventoryComponent.Hotbar.getComponentType());
                    row.quickAction(control, storage.getInventory(), hotbar == null ? null : hotbar.getInventory(),
                            player::sendMessage);
                }
                storage.markDirty();
            });
            return true;
        }
        if (packet instanceof DropItemStack drop) {
            int control = controlSlot(drop.inventorySectionId, drop.slotId, capacity);
            if (control < 0) return false;
            runOnNativeInventory(player, row, capacity, (storage, store) -> {
                if (TrashRow.isFilter(control)) row.setFilter(control, null);
                storage.markDirty();
            });
            return true;
        }
        if (packet instanceof SetCreativeItem set && (controlSlot(set.inventorySectionId, set.slotId, capacity) >= 0
                || (set.item != null && TrashRow.isMarkerId(set.item.itemId)))) {
            refreshPlayerInventory(player, row);
            return true;
        }
        if (packet instanceof SmartGiveCreativeItem give && give.item != null && TrashRow.isMarkerId(give.item.itemId)
                || packet instanceof DropCreativeItem drop && drop.item != null && TrashRow.isMarkerId(drop.item.itemId)) {
            refreshPlayerInventory(player, row);
            return true;
        }
        return false;
    }

    private void refreshPlayerInventory(PlayerRef player, TrashRow row) {
        runOnWorld(player, row, (storage, store) -> {
            storage.markDirty();
            var ref = player.getReference();
            var hotbar = store.getComponent(ref, InventoryComponent.Hotbar.getComponentType());
            var backpack = store.getComponent(ref, InventoryComponent.Backpack.getComponentType());
            if (hotbar != null) hotbar.markDirty();
            if (backpack != null) backpack.markDirty();
        });
    }

    private void move(PlayerRef player, TrashRow row, MoveItemStack move,
                      int fromControl, int toControl,
                      InventoryComponent.Storage storage, Store<EntityStore> store) {
        storage.markDirty();
        if (move.quantity <= 0) return;

        var ref = player.getReference();
        if (fromControl >= 0) {
            if (toControl >= 0) return;
            var destination = playerSection(ref, store, move.toSectionId);
            if (TrashRow.isFilter(fromControl)) row.setFilter(fromControl, null);
            if (destination == null) return;
            destination.markDirty();
            if (fromControl == TrashRow.TRASH && isValid(destination.getInventory(), move.toSlotId)) {
                row.takeFromTrash(destination.getInventory(), (short) move.toSlotId, move.quantity);
            }
            return;
        }

        var source = playerSection(ref, store, move.fromSectionId);
        if (source == null) return;
        source.markDirty();
        var inventory = source.getInventory();
        if (!isValid(inventory, move.fromSlotId)) return;
        var stack = inventory.getItemStack((short) move.fromSlotId);
        if (ItemStack.isEmpty(stack) || TrashRow.isMarker(stack)) return;

        if (TrashRow.isFilter(toControl)) {
            row.setFilter(toControl, stack);
        } else if (toControl == TrashRow.TRASH) {
            row.deposit(inventory, (short) move.fromSlotId, move.quantity, player::sendMessage);
        }
    }

    private void runOnNativeInventory(PlayerRef player, TrashRow row, int capacity, InventoryAction action) {
        if (row.isCustomPage()) return;
        runOnWorld(player, row, (storage, store) -> {
            if (row.isCustomPage() || storage.getInventory().getCapacity() != capacity) return;
            if (store.getComponent(player.getReference(), PreventInventoryAccess.getComponentType()) != null) return;
            action.run(storage, store);
        });
    }

    private void runOnWorld(PlayerRef player, TrashRow row, InventoryAction action) {
        var ref = player.getReference();
        if (ref == null || !ref.isValid()) return;
        var store = ref.getStore();
        store.getExternalData().getWorld().execute(() -> {
            if (!ref.isValid() || player.getReference() != ref || !connections.containsKey(player)) return;
            var storage = store.getComponent(ref, InventoryComponent.Storage.getComponentType());
            if (storage != null && row.isActive(store.getComponent(ref, contentsType))) action.run(storage, store);
        });
    }

    private static boolean hasCustomPage(Ref<EntityStore> ref, Store<EntityStore> store) {
        var player = store.getComponent(ref, Player.getComponentType());
        if (player == null) return false;
        var pages = player.getPageManager();
        return pages.getCustomPage() != null || pages.getActiveServersidePage() != null;
    }

    private void refreshAfterPageDismiss(PlayerRef player) {
        var row = rows.get(player.getUuid());
        if (row == null || !row.isCustomPage()) return;
        // The native handler queues its dismissal before this task on the world thread.
        runOnWorld(player, row, (storage, store) -> {
            if (row.setCustomPage(hasCustomPage(player.getReference(), store))) storage.markDirty();
        });
    }

    private void handleOutbound(PlayerRef player, Packet packet) {
        if (packet instanceof UpdatePlayerInventory update && update.storage != null) {
            var row = rows.get(player.getUuid());
            if (row != null) update.storage = projectStorage(update.storage, row);
            return;
        }
        var customPage = customPageTransition(packet);
        if (customPage == null) return;
        var row = rows.get(player.getUuid());
        if (row != null && row.setCustomPage(customPage)) {
            runOnWorld(player, row, (storage, store) -> storage.markDirty());
        }
    }

    static Boolean customPageTransition(Packet packet) {
        if (packet instanceof SetPage page) {
            return page.page == Page.Custom || page.page == Page.Serverside;
        }
        if (packet instanceof CustomPage page && page.isInitial) return true;
        if (packet instanceof UpdateServersideUIPage page && page.commands != null) {
            for (var command : page.commands) {
                if (command instanceof InitServersideUICommand) return true;
            }
        }
        return null;
    }

    static InventorySection projectStorage(InventorySection storage, TrashRow row) {
        var display = row.display();
        if (display.isEmpty()) return storage;
        int capacity = storage.capacity;
        row.setStorageCapacity(capacity);
        if (row.isCustomPage() || capacity > Short.MAX_VALUE - TrashRow.SLOT_COUNT) return storage;
        var items = storage.items == null ? new HashMap<Integer, ItemWithAllMetadata>() : new HashMap<>(storage.items);
        // Only the native inventory packet gains extra slots. Other mods read the real container.
        display.forEach((slot, stack) -> items.put(capacity + slot, describeSlot(stack.toPacket(), slot)));
        return new InventorySection(items, (short) (capacity + TrashRow.SLOT_COUNT));
    }

    static ItemWithAllMetadata describeSlot(ItemWithAllMetadata stack, int slot) {
        String item = switch (slot) {
            case TrashRow.FIRST_FILTER, TrashRow.SECOND_FILTER -> "Filter";
            case TrashRow.TRASH_ALL -> "TrashAll";
            case TrashRow.RESTORE -> "Restore";
            case TrashRow.TRASH -> "Trash";
            default -> throw new IllegalArgumentException("Unexpected trash-row slot " + slot);
        };
        var description = Message.translation("server.items.TrashSlots_" + item + ".description");
        if (slot != TrashRow.TRASH) {
            description.param("click", Message.raw(CLICK_INSTRUCTION).bold(true));
        }
        var result = new ItemWithAllMetadata(stack);
        var metadata = stack.metadata == null ? new BsonDocument() : BsonDocument.parse(stack.metadata);
        var info = new ExtraInfo();
        var previous = ItemDisplayMetadata.KEYED_CODEC.getOrNull(metadata, info);
        var name = previous == null ? null : previous.getName();
        // Only decorate the packet. The actual item's metadata and stacking are unchanged.
        ItemDisplayMetadata.KEYED_CODEC.put(metadata, new ItemDisplayMetadata(name, description), info);
        result.metadata = metadata.toJson();
        return result;
    }

    private static InventoryComponent playerSection(Ref<EntityStore> ref, Store<EntityStore> store, int section) {
        return switch (section) {
            case STORAGE -> store.getComponent(ref, InventoryComponent.Storage.getComponentType());
            case InventoryComponent.HOTBAR_SECTION_ID -> store.getComponent(ref, InventoryComponent.Hotbar.getComponentType());
            case InventoryComponent.BACKPACK_SECTION_ID -> store.getComponent(ref, InventoryComponent.Backpack.getComponentType());
            default -> null;
        };
    }

    static int controlSlot(int section, int slot, int capacity) {
        if (section != STORAGE || slot < capacity || slot >= capacity + TrashRow.SLOT_COUNT) return -1;
        return slot - capacity;
    }

    private static boolean isValid(ItemContainer inventory, int slot) {
        return slot >= 0 && slot < inventory.getCapacity();
    }

    @FunctionalInterface
    private interface InventoryAction {
        void run(InventoryComponent.Storage storage, Store<EntityStore> store);
    }

    private record HandlerHook(Consumer<ToServerPacket> original, Consumer<ToServerPacket> replacement) { }
}
