package com.coinsmp;

import org.bukkit.*;
import org.bukkit.command.*;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.block.CrafterCraftEvent;
import org.bukkit.event.entity.*;
import org.bukkit.event.inventory.*;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.util.*;

public class CoinSMP extends JavaPlugin implements Listener {
    private static final long MAX = 1_000_000_000L;
    private NamespacedKey coinKey;
    private File file;
    private YamlConfiguration data;
    private final Map<String, Long> killCooldown = new HashMap<>();

    /** Marks our shop window and remembers what each slot sells. */
    private static class Shop implements InventoryHolder {
        Inventory inv;
        final Map<Integer, Offer> offers = new HashMap<>();
        @Override public Inventory getInventory() { return inv; }
    }
    private record Offer(Material material, int amount, long price) {}

    @Override
    public void onEnable() {
        saveDefaultConfig();
        coinKey = new NamespacedKey(this, "coin");
        file = new File(getDataFolder(), "balances.yml");
        data = YamlConfiguration.loadConfiguration(file);
        getServer().getPluginManager().registerEvents(this, this);
    }

    // ---------- accounts ----------
    private long balance(UUID id) { return data.getLong(id.toString(), 0); }

    private void setBalance(UUID id, long value) {
        data.set(id.toString(), Math.max(0, Math.min(MAX, value)));
        try { data.save(file); }
        catch (IOException e) { getLogger().severe("Could not save balances: " + e.getMessage()); }
    }

    // ---------- coin items ----------
    private ItemStack coin(int amount) {
        ItemStack item = new ItemStack(Material.GOLD_NUGGET, amount);
        ItemMeta meta = item.getItemMeta();
        meta.setDisplayName(ChatColor.GOLD + "Coin");
        meta.setLore(List.of(ChatColor.GRAY + "Use /deposit to bank it"));
        meta.setEnchantmentGlintOverride(true);
        meta.getPersistentDataContainer().set(coinKey, PersistentDataType.BYTE, (byte) 1);
        item.setItemMeta(meta);
        return item;
    }

    private boolean isCoin(ItemStack item) {
        return item != null && item.hasItemMeta()
                && item.getItemMeta().getPersistentDataContainer().has(coinKey, PersistentDataType.BYTE);
    }

    private long space(Player p, ItemStack like) {
        long room = 0;
        for (ItemStack s : p.getInventory().getStorageContents()) {
            if (s == null || s.getType().isAir()) room += like.getMaxStackSize();
            else if (s.isSimilar(like)) room += Math.max(0, s.getMaxStackSize() - s.getAmount());
        }
        return room;
    }

    private void give(Player p, ItemStack like, long amount) {
        while (amount > 0) {
            ItemStack stack = like.clone();
            stack.setAmount((int) Math.min(amount, like.getMaxStackSize()));
            amount -= stack.getAmount();
            p.getInventory().addItem(stack);
        }
    }

    private void drop(Location loc, int amount) {
        while (amount > 0) {
            int n = Math.min(amount, 64);
            loc.getWorld().dropItemNaturally(loc, coin(n));
            amount -= n;
        }
    }

    // ---------- commands ----------
    private long parse(String text) {
        try {
            long n = Long.parseLong(text);
            return n > 0 && n <= MAX ? n : -1;
        } catch (NumberFormatException e) { return -1; }
    }

    private void msg(CommandSender to, String text) {
        to.sendMessage(ChatColor.GOLD + "[Coins] " + ChatColor.YELLOW + text);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (cmd.getName().equals("coinsadmin")) return admin(sender, args);
        if (!(sender instanceof Player p)) { msg(sender, "Players only."); return true; }
        UUID id = p.getUniqueId();

        switch (cmd.getName()) {
            case "balance" -> msg(p, "Your account: " + balance(id) + " coins");
            case "shop" -> openShop(p);
            case "withdraw" -> {
                long n = args.length == 1 ? parse(args[0]) : -1;
                if (n < 0) return false;
                if (n > balance(id)) msg(p, "You don't have that many.");
                else if (n > space(p, coin(1))) msg(p, "Not enough inventory space.");
                else {
                    setBalance(id, balance(id) - n);
                    give(p, coin(1), n);
                    msg(p, "Withdrew " + n + " coins.");
                }
            }
            case "deposit" -> {
                long want = args.length == 0 ? MAX : parse(args[0]);
                if (want < 0) return false;
                want = Math.min(want, MAX - balance(id));
                long taken = 0;
                PlayerInventory inv = p.getInventory();
                for (int i = 0; i < inv.getSize() && taken < want; i++) {
                    ItemStack s = inv.getItem(i);
                    if (!isCoin(s)) continue;
                    int n = (int) Math.min(s.getAmount(), want - taken);
                    taken += n;
                    if (n == s.getAmount()) inv.setItem(i, null);
                    else { s.setAmount(s.getAmount() - n); inv.setItem(i, s); }
                }
                setBalance(id, balance(id) + taken);
                msg(p, taken == 0 ? "No coins to deposit." : "Deposited " + taken + " coins.");
            }
            case "pay" -> {
                if (args.length != 2) return false;
                Player to = Bukkit.getPlayerExact(args[0]);
                long n = parse(args[1]);
                if (to == null || to.equals(p)) msg(p, "Pick another online player.");
                else if (n < 0 || n > balance(id)) msg(p, "Invalid amount or not enough coins.");
                else if (balance(to.getUniqueId()) + n > MAX) msg(p, "Their account is full.");
                else {
                    setBalance(id, balance(id) - n);
                    setBalance(to.getUniqueId(), balance(to.getUniqueId()) + n);
                    msg(p, "Sent " + n + " coins to " + to.getName());
                    msg(to, p.getName() + " sent you " + n + " coins");
                }
            }
        }
        return true;
    }

    private boolean admin(CommandSender sender, String[] args) {
        if (args.length == 1 && args[0].equalsIgnoreCase("reload")) {
            reloadConfig();
            msg(sender, "Config reloaded.");
            return true;
        }
        if (args.length != 3) return false;
        OfflinePlayer target = Bukkit.getOfflinePlayerIfCached(args[1]);
        long n = args[2].equals("0") ? 0 : parse(args[2]);
        if (target == null || n < 0) { msg(sender, "Unknown player or bad amount."); return true; }
        UUID id = target.getUniqueId();
        switch (args[0].toLowerCase()) {
            case "add" -> setBalance(id, balance(id) + n);
            case "remove" -> setBalance(id, balance(id) - n);
            case "set" -> setBalance(id, n);
            default -> { return false; }
        }
        msg(sender, args[1] + " now has " + balance(id) + " coins.");
        return true;
    }

    // ---------- shop ----------
    private void openShop(Player p) {
        Shop shop = new Shop();
        shop.inv = Bukkit.createInventory(shop, 54, "Coin Shop");
        int slot = 0;
        for (Map<?, ?> entry : getConfig().getMapList("shop")) {
            if (slot >= 54) break;
            Material m = Material.matchMaterial(String.valueOf(entry.get("item")));
            if (m == null || !m.isItem() || !(entry.get("amount") instanceof Number a)
                    || !(entry.get("price") instanceof Number c)
                    || a.intValue() < 1 || c.longValue() < 1) {
                getLogger().warning("Skipping bad shop entry: " + entry);
                continue;
            }
            Offer offer = new Offer(m, a.intValue(), c.longValue());
            ItemStack icon = new ItemStack(m, Math.min(offer.amount(), m.getMaxStackSize()));
            ItemMeta meta = icon.getItemMeta();
            meta.setLore(List.of(ChatColor.GOLD + "Price: " + offer.price() + " coins",
                    ChatColor.GRAY + "You get: " + offer.amount()));
            icon.setItemMeta(meta);
            shop.inv.setItem(slot, icon);
            shop.offers.put(slot++, offer);
        }
        p.openInventory(shop.inv);
    }

    @EventHandler
    public void onClick(InventoryClickEvent e) {
        if (!(e.getView().getTopInventory().getHolder() instanceof Shop shop)) return;
        e.setCancelled(true);
        Offer offer = shop.offers.get(e.getRawSlot());
        if (offer == null || !(e.getWhoClicked() instanceof Player p)) return;
        UUID id = p.getUniqueId();
        ItemStack item = new ItemStack(offer.material());
        if (balance(id) < offer.price()) msg(p, "Not enough coins in your account.");
        else if (space(p, item) < offer.amount()) msg(p, "Not enough inventory space.");
        else {
            setBalance(id, balance(id) - offer.price());
            give(p, item, offer.amount());
            msg(p, "Bought! You have " + balance(id) + " coins left.");
        }
    }

    @EventHandler
    public void onDrag(InventoryDragEvent e) {
        if (e.getView().getTopInventory().getHolder() instanceof Shop) e.setCancelled(true);
    }

    // ---------- earning coins (they drop, never auto-deposit) ----------
    @EventHandler
    public void onPlayerDeath(PlayerDeathEvent e) {
        Player victim = e.getEntity();
        Player killer = victim.getKiller();
        if (killer == null || killer.equals(victim)) return;
        String pair = killer.getUniqueId() + ":" + victim.getUniqueId();
        long now = System.currentTimeMillis();
        if (now < killCooldown.getOrDefault(pair, 0L)) return;
        killCooldown.put(pair, now + getConfig().getLong("same-player-cooldown-minutes") * 60_000);
        drop(victim.getLocation(), getConfig().getInt("player-kill-coins"));
    }

    @EventHandler
    public void onMobDeath(EntityDeathEvent e) {
        if (!(e.getEntity() instanceof Enemy) || e.getEntity().getKiller() == null) return;
        if (Math.random() < getConfig().getDouble("mob-drop-chance"))
            drop(e.getEntity().getLocation(), getConfig().getInt("mob-drop-coins"));
    }

    // ---------- stop coins being crafted into other things ----------
    @EventHandler
    public void onCraft(PrepareItemCraftEvent e) {
        for (ItemStack s : e.getInventory().getMatrix())
            if (isCoin(s)) { e.getInventory().setResult(null); return; }
    }

    @EventHandler
    public void onCrafter(CrafterCraftEvent e) {
        if (e.getBlock().getState() instanceof org.bukkit.block.Crafter c)
            for (ItemStack s : c.getInventory().getContents())
                if (isCoin(s)) { e.setCancelled(true); return; }
    }
}
