package local.trashslots;

import com.hypixel.hytale.codec.KeyedCodec;
import com.hypixel.hytale.codec.builder.BuilderCodec;
import com.hypixel.hytale.component.Component;
import com.hypixel.hytale.server.core.inventory.container.SimpleItemContainer;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;

final class TrashContents implements Component<EntityStore> {
    static final BuilderCodec<TrashContents> CODEC = BuilderCodec.builder(TrashContents.class, TrashContents::new)
            .append(new KeyedCodec<>("Contents", SimpleItemContainer.CODEC),
                    (data, contents) -> data.inventory = contents, data -> data.inventory)
            .add()
            .build();

    private SimpleItemContainer inventory = new SimpleItemContainer((short) 1);

    SimpleItemContainer inventory() {
        return inventory;
    }

    @Override
    public TrashContents clone() {
        var copy = new TrashContents();
        copy.inventory = inventory.clone();
        return copy;
    }
}
