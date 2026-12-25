package de.drhadrian.oGraves.grave;

import org.bukkit.inventory.ItemStack;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * Encodes a grave's items (or the items of a loot log entry) as bytes for storage. Each item keeps
 * its slot and Paper's own item serialization, so every component (enchantments, names, contents
 * of shulker boxes, ...) survives exactly, also across server updates.
 *
 * <p>Format: version byte {@value #VERSION}, item count, then per item its slot, the length of the
 * item data and the data itself.
 */
public final class GraveItems {

    public static final byte VERSION = 1;
    /** Upper bound for a sane entry count; anything above means the data is corrupt. */
    private static final int MAX_ITEMS = 10_000;

    private GraveItems() {
    }

    public static byte[] encode(final Collection<GraveItem> items) {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeByte(VERSION);
            out.writeInt(items.size());
            for (final GraveItem item : items) {
                final byte[] data = item.item().serializeAsBytes();
                out.writeInt(item.slot());
                out.writeInt(data.length);
                out.write(data);
            }
        } catch (final IOException e) {
            throw new IllegalStateException("writing to memory can't fail", e);
        }
        return bytes.toByteArray();
    }

    /** Plain stacks (loot log entries) are stored without slots. */
    public static byte[] encodeStacks(final Collection<ItemStack> stacks) {
        final List<GraveItem> items = new ArrayList<>(stacks.size());
        for (final ItemStack stack : stacks) {
            items.add(new GraveItem(GraveItem.NO_SLOT, stack));
        }
        return encode(items);
    }

    /**
     * Reads what {@link #encode} wrote.
     *
     * @throws IllegalArgumentException if the data is corrupt or an item can't be read
     */
    public static List<GraveItem> decode(final byte[] data) {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(data))) {
            final byte version = in.readByte();
            if (version != VERSION) {
                throw new IllegalArgumentException("unknown item format version " + version);
            }
            final int count = in.readInt();
            if (count < 0 || count > MAX_ITEMS) {
                throw new IllegalArgumentException("invalid item count " + count);
            }
            final List<GraveItem> items = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                final int slot = in.readInt();
                final int length = in.readInt();
                if (length <= 0 || length > in.available()) {
                    throw new IllegalArgumentException("invalid item length " + length);
                }
                final byte[] itemData = new byte[length];
                in.readFully(itemData);
                items.add(new GraveItem(slot, ItemStack.deserializeBytes(itemData)));
            }
            if (in.available() > 0) {
                throw new IllegalArgumentException(in.available() + " unexpected bytes after the items");
            }
            return items;
        } catch (final IOException e) {
            throw new IllegalArgumentException("truncated item data", e);
        }
    }

    /** The stacks only, in order. */
    public static List<ItemStack> stacks(final Collection<GraveItem> items) {
        final List<ItemStack> out = new ArrayList<>(items.size());
        for (final GraveItem item : items) {
            out.add(item.item());
        }
        return out;
    }

    /** Total number of items (sum of the stack sizes). */
    public static int count(final Collection<GraveItem> items) {
        int total = 0;
        for (final GraveItem item : items) {
            total += item.item().getAmount();
        }
        return total;
    }

    /** Total number of items in plain stacks. */
    public static int countStacks(final Collection<ItemStack> stacks) {
        int total = 0;
        for (final ItemStack stack : stacks) {
            total += stack.getAmount();
        }
        return total;
    }
}
