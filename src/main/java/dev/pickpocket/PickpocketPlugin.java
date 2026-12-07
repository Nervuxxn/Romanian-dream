package dev.pickpocket;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public final class PickpocketPlugin extends JavaPlugin implements Listener {

    private static final LegacyComponentSerializer LEGACY = LegacyComponentSerializer.legacyAmpersand();

    // Victim GUI layout (54 slots):
    // 0-26 victim main inventory, 27-35 victim hotbar, 36-44 divider, 45-53 controls
    private static final int SLOT_INFO = 45;
    private static final int SLOT_SCRAMBLE = 48;
    private static final int SLOT_DROP = 49;
    private static final int SLOT_LEAVE = 50;
    private static final int SLOT_SELECTOR_CLOSE = 49;

    private NamespacedKey pouchKey;
    private final Map<UUID, Long> cooldowns = new HashMap<>();
    private final Map<UUID, Session> sessions = new HashMap<>();
    private final Set<Material> blacklist = EnumSet.noneOf(Material.class);

    // ---------- Holders ----------

    private static final class Session {
        final UUID thief;
        final UUID victim;
        final long expiresAt;
        Inventory inv;

        Session(UUID thief, UUID victim, long expiresAt) {
            this.thief = thief;
            this.victim = victim;
            this.expiresAt = expiresAt;
        }
    }

    private static final class SelectorHolder implements InventoryHolder {
        final Map<Integer, UUID> targets = new LinkedHashMap<>();
        Inventory inv;

        @Override
        public Inventory getInventory() {
            return inv;
        }
    }

    private static final class VictimHolder implements InventoryHolder {
        final Session session;

        VictimHolder(Session session) {
            this.session = session;
        }

        @Override
        public Inventory getInventory() {
            return session.inv;
        }
    }

    // ---------- Lifecycle ----------

    @Override
    public void onEnable() {
        saveDefaultConfig();
        pouchKey = new NamespacedKey(this, "pickpocket_pouch");
        loadBlacklist();
        getServer().getPluginManager().registerEvents(this, this);
        getServer().getScheduler().runTaskTimer(this, this::tickSessions, 10L, 10L);
    }

    private void loadBlacklist() {
        blacklist.clear();
        for (String s : getConfig().getStringList("blacklist")) {
            Material m = Material.matchMaterial(s);
            if (m != null) blacklist.add(m);
            else getLogger().warning("Unknown blacklist material: " + s);
        }
    }

    // ---------- Text helpers ----------

    private Component c(String legacy) {
        return LEGACY.deserialize(legacy).decoration(TextDecoration.ITALIC, false);
    }

    private void msg(Player p, String key, Map<String, String> placeholders) {
        String text = getConfig().getString("messages." + key, key);
        for (Map.Entry<String, String> en : placeholders.entrySet()) {
            text = text.replace("{" + en.getKey() + "}", en.getValue());
        }
        p.sendMessage(LEGACY.deserialize(getConfig().getString("messages.prefix", "") + text));
    }

    private String prettyName(Material m) {
        StringBuilder sb = new StringBuilder();
        for (String s : m.name().toLowerCase().split("_")) {
            if (sb.length() > 0) sb.append(' ');
            sb.append(Character.toUpperCase(s.charAt(0))).append(s.substring(1));
        }
        return sb.toString();
    }

    // ---------- Pouch item ----------

    private ItemStack createPouch() {
        Material mat = Material.matchMaterial(getConfig().getString("pouch.material", "BLACK_BUNDLE"));
        if (mat == null) mat = Material.BLACK_BUNDLE;
        ItemStack item = new ItemStack(mat);
        ItemMeta meta = item.getItemMeta();
        meta.displayName(c(getConfig().getString("pouch.name", "&6Thief's Pouch")));
        List<Component> lore = new ArrayList<>();
        for (String l : getConfig().getStringList("pouch.lore")) lore.add(c(l));
        meta.lore(lore);
        meta.getPersistentDataContainer().set(pouchKey, PersistentDataType.BYTE, (byte) 1);
        item.setItemMeta(meta);
        return item;
    }

    private boolean isPouch(ItemStack item) {
        if (item == null || !item.hasItemMeta()) return false;
        return item.getItemMeta().getPersistentDataContainer().has(pouchKey, PersistentDataType.BYTE);
    }

    private boolean isProtected(ItemStack item) {
        return blacklist.contains(item.getType()) || isPouch(item);
    }

    private ItemStack icon(Material m, String name, String... lore) {
        ItemStack it = new ItemStack(m);
        ItemMeta meta = it.getItemMeta();
        meta.displayName(c(name));
        if (lore.length > 0) {
            List<Component> l = new ArrayList<>();
            for (String s : lore) l.add(c(s));
            meta.lore(l);
        }
        it.setItemMeta(meta);
        return it;
    }

    // ---------- Starting a pickpocket ----------

    /** Right-click the pouch in the air or on a block: open the target selector. */
    @EventHandler
    public void onUsePouch(PlayerInteractEvent e) {
        if (e.getHand() != EquipmentSlot.HAND) return;
        if (e.getAction() != Action.RIGHT_CLICK_AIR && e.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        Player thief = e.getPlayer();
        if (!isPouch(thief.getInventory().getItemInMainHand())) return;
        e.setCancelled(true);
        if (!canStart(thief)) return;
        openSelector(thief);
    }

    /** Right-click a player with the pouch: target them directly. */
    @EventHandler
    public void onUsePouchOnPlayer(PlayerInteractEntityEvent e) {
        if (e.getHand() != EquipmentSlot.HAND) return;
        if (!(e.getRightClicked() instanceof Player victim)) return;
        Player thief = e.getPlayer();
        if (!isPouch(thief.getInventory().getItemInMainHand())) return;
        e.setCancelled(true);
        if (!canStart(thief)) return;
        if (!validTarget(thief, victim)) {
            msg(thief, "invalid-target", Map.of());
            return;
        }
        startSession(thief, victim);
    }

    private boolean isAllowed(Player p) {
        List<String> allowed = getConfig().getStringList("allowed-players");
        if (allowed.isEmpty()) return true;
        for (String name : allowed) {
            if (name.equalsIgnoreCase(p.getName())) return true;
        }
        return false;
    }

    private boolean canStart(Player thief) {
        if (!isAllowed(thief)) {
            msg(thief, "not-allowed", Map.of());
            return false;
        }
        if (!thief.hasPermission("pickpocket.use")) {
            msg(thief, "no-permission", Map.of());
            return false;
        }
        long left = cooldowns.getOrDefault(thief.getUniqueId(), 0L) - System.currentTimeMillis();
        if (left > 0) {
            msg(thief, "cooldown", Map.of("seconds", String.valueOf((left + 999) / 1000)));
            return false;
        }
        return true;
    }

    private boolean validTarget(Player thief, Player victim) {
        if (victim == null || !victim.isOnline() || victim.equals(thief)) return false;
        if (victim.getGameMode() == GameMode.SPECTATOR) return false;
        if (victim.hasPermission("pickpocket.immune")) return false;
        return inRange(thief, victim);
    }

    private boolean inRange(Player a, Player b) {
        if (!a.getWorld().equals(b.getWorld())) return false;
        double r = getConfig().getDouble("range", 30.0);
        return a.getLocation().distanceSquared(b.getLocation()) <= r * r;
    }

    private void openSelector(Player thief) {
        List<Player> nearby = new ArrayList<>();
        for (Player p : thief.getWorld().getPlayers()) {
            if (validTarget(thief, p)) nearby.add(p);
        }
        if (nearby.isEmpty()) {
            msg(thief, "no-targets", Map.of());
            return;
        }

        SelectorHolder holder = new SelectorHolder();
        Inventory inv = Bukkit.createInventory(holder, 54, c(getConfig().getString("gui.selector-title", "Choose a target")));
        holder.inv = inv;

        int slot = 0;
        for (Player p : nearby) {
            if (slot >= 45) break;
            ItemStack head = new ItemStack(Material.PLAYER_HEAD);
            SkullMeta meta = (SkullMeta) head.getItemMeta();
            meta.setOwningPlayer(p);
            meta.displayName(c("&e" + p.getName()));
            long dist = Math.round(thief.getLocation().distance(p.getLocation()));
            meta.lore(List.of(c("&7" + dist + " blocks away"), c("&aClick to pickpocket")));
            head.setItemMeta(meta);
            inv.setItem(slot, head);
            holder.targets.put(slot, p.getUniqueId());
            slot++;
        }
        inv.setItem(SLOT_SELECTOR_CLOSE, icon(Material.BARRIER, "&cClose"));
        thief.openInventory(inv);
    }

    private void startSession(Player thief, Player victim) {
        if (!canStart(thief) || !validTarget(thief, victim)) return;

        long seconds = getConfig().getLong("session-seconds", 30);
        Session s = new Session(thief.getUniqueId(), victim.getUniqueId(),
                System.currentTimeMillis() + seconds * 1000L);
        String title = getConfig().getString("gui.victim-title", "Pickpocketing {victim}")
                .replace("{victim}", victim.getName());
        s.inv = Bukkit.createInventory(new VictimHolder(s), 54, c(title));
        refresh(s, victim);
        sessions.put(thief.getUniqueId(), s);
        thief.openInventory(s.inv);
    }

    // ---------- Rendering the victim GUI ----------

    private static int guiToVictim(int g) {
        return g < 27 ? g + 9 : g - 27;
    }

    private void refresh(Session s, Player victim) {
        Inventory inv = s.inv;
        PlayerInventory vi = victim.getInventory();

        for (int g = 0; g < 36; g++) {
            ItemStack real = vi.getItem(guiToVictim(g));
            if (real == null || real.getType().isAir()) {
                inv.setItem(g, null);
                continue;
            }
            ItemStack shown = real.clone();
            ItemMeta m = shown.getItemMeta();
            if (m != null) {
                List<Component> lore = m.lore() == null ? new ArrayList<>() : new ArrayList<>(m.lore());
                lore.add(c(isProtected(real) ? "&cCannot be stolen" : "&eClick to steal"));
                m.lore(lore);
                shown.setItemMeta(m);
            }
            inv.setItem(g, shown);
        }

        ItemStack filler = icon(Material.GRAY_STAINED_GLASS_PANE, " ");
        for (int i = 36; i < 54; i++) inv.setItem(i, filler);

        long secs = Math.max(0, (s.expiresAt - System.currentTimeMillis()) / 1000);
        inv.setItem(SLOT_INFO, icon(Material.PAPER, "&e" + victim.getName(), "&7Time left: &f" + secs + "s"));

        if (getConfig().getBoolean("actions.scramble.enabled", true)) {
            inv.setItem(SLOT_SCRAMBLE, icon(Material.ENDER_PEARL, "&dScramble inventory",
                    "&7Shuffle everything in their", "&7inventory around."));
        }
        if (getConfig().getBoolean("actions.force-drop.enabled", true)) {
            inv.setItem(SLOT_DROP, icon(Material.DROPPER, "&6Force drop",
                    "&7Make them drop " + getConfig().getInt("actions.force-drop.stacks", 3) + " random stacks."));
        }
        inv.setItem(SLOT_LEAVE, icon(Material.BARRIER, "&cLeave"));
    }

    // ---------- Click handling ----------

    @EventHandler
    public void onClick(InventoryClickEvent e) {
        Inventory top = e.getView().getTopInventory();
        InventoryHolder holder = top.getHolder(false);
        if (!(holder instanceof SelectorHolder) && !(holder instanceof VictimHolder)) return;

        e.setCancelled(true);
        if (!(e.getWhoClicked() instanceof Player thief)) return;
        if (e.getClickedInventory() != top) return;
        int slot = e.getRawSlot();

        if (holder instanceof SelectorHolder sh) {
            if (slot == SLOT_SELECTOR_CLOSE) {
                Bukkit.getScheduler().runTask(this, () -> thief.closeInventory());
                return;
            }
            UUID target = sh.targets.get(slot);
            if (target == null) return;
            Bukkit.getScheduler().runTask(this, () -> {
                Player victim = Bukkit.getPlayer(target);
                if (victim == null || !validTarget(thief, victim)) {
                    msg(thief, "invalid-target", Map.of());
                    thief.closeInventory();
                    return;
                }
                startSession(thief, victim);
            });
        } else if (holder instanceof VictimHolder vh) {
            handleVictimClick(thief, vh.session, slot);
        }
    }

    @EventHandler
    public void onDrag(InventoryDragEvent e) {
        InventoryHolder h = e.getView().getTopInventory().getHolder(false);
        if (h instanceof SelectorHolder || h instanceof VictimHolder) e.setCancelled(true);
    }

    @EventHandler
    public void onClose(InventoryCloseEvent e) {
        InventoryHolder h = e.getInventory().getHolder(false);
        if (h instanceof VictimHolder vh) {
            UUID id = e.getPlayer().getUniqueId();
            if (sessions.get(id) == vh.session) {
                sessions.remove(id);
                startCooldown(id);
            }
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        UUID id = e.getPlayer().getUniqueId();
        if (sessions.remove(id) != null) startCooldown(id);
    }

    private void handleVictimClick(Player thief, Session s, int slot) {
        if (sessions.get(thief.getUniqueId()) != s) return;
        Player victim = Bukkit.getPlayer(s.victim);
        if (victim == null) {
            endSession(thief, "victim-left");
            return;
        }
        if (!inRange(thief, victim)) {
            endSession(thief, "too-far");
            return;
        }

        if (slot == SLOT_LEAVE) {
            endSession(thief, null);
        } else if (slot < 36) {
            doSteal(thief, victim, s, slot);
        } else if (slot == SLOT_SCRAMBLE) {
            doScramble(thief, victim, s);
        } else if (slot == SLOT_DROP) {
            doForceDrop(thief, victim, s);
        }
    }

    // ---------- Actions ----------

    private void doSteal(Player thief, Player victim, Session s, int guiSlot) {
        int vs = guiToVictim(guiSlot);
        ItemStack real = victim.getInventory().getItem(vs);
        if (real == null || real.getType().isAir()) return;
        if (isProtected(real)) {
            msg(thief, "cannot-steal", Map.of());
            return;
        }

        int max = getConfig().getInt("max-steal-amount", 8);
        int amount = (max <= 0) ? real.getAmount() : Math.min(max, real.getAmount());
        ItemStack stolen = real.clone();
        stolen.setAmount(amount);

        if (amount >= real.getAmount()) {
            victim.getInventory().setItem(vs, null);
        } else {
            real.setAmount(real.getAmount() - amount);
            victim.getInventory().setItem(vs, real);
        }
        for (ItemStack left : thief.getInventory().addItem(stolen).values()) {
            thief.getWorld().dropItemNaturally(thief.getLocation(), left);
        }

        msg(thief, "stole", Map.of("amount", String.valueOf(amount), "item", prettyName(stolen.getType())));
        refresh(s, victim);
    }

    private void doScramble(Player thief, Player victim, Session s) {
        if (!getConfig().getBoolean("actions.scramble.enabled", true)) return;
        if (!thief.hasPermission("pickpocket.scramble")) {
            msg(thief, "no-permission", Map.of());
            return;
        }

        List<ItemStack> list = new ArrayList<>(Arrays.asList(victim.getInventory().getStorageContents()));
        Collections.shuffle(list);
        victim.getInventory().setStorageContents(list.toArray(new ItemStack[0]));
        victim.updateInventory();

        msg(thief, "scrambled", Map.of("victim", victim.getName()));
        msg(victim, "victim-scrambled", Map.of());
        refresh(s, victim);
    }

    private void doForceDrop(Player thief, Player victim, Session s) {
        if (!getConfig().getBoolean("actions.force-drop.enabled", true)) return;
        if (!thief.hasPermission("pickpocket.forcedrop")) {
            msg(thief, "no-permission", Map.of());
            return;
        }

        PlayerInventory vi = victim.getInventory();
        List<Integer> slots = new ArrayList<>();
        for (int i = 0; i < 36; i++) {
            ItemStack it = vi.getItem(i);
            if (it != null && !it.getType().isAir() && !isProtected(it)) slots.add(i);
        }
        Collections.shuffle(slots);
        int stacks = Math.min(getConfig().getInt("actions.force-drop.stacks", 3), slots.size());
        for (int i = 0; i < stacks; i++) {
            int slot = slots.get(i);
            ItemStack it = vi.getItem(slot);
            vi.setItem(slot, null);
            victim.getWorld().dropItemNaturally(victim.getLocation(), it);
        }
        victim.updateInventory();

        msg(thief, "dropped", Map.of("victim", victim.getName()));
        msg(victim, "victim-dropped", Map.of());
        refresh(s, victim);
    }

    // ---------- Sessions ----------

    private void tickSessions() {
        long now = System.currentTimeMillis();
        for (Session s : new ArrayList<>(sessions.values())) {
            Player thief = Bukkit.getPlayer(s.thief);
            if (thief == null) {
                sessions.remove(s.thief);
                continue;
            }
            Player victim = Bukkit.getPlayer(s.victim);
            if (victim == null) {
                endSession(thief, "victim-left");
            } else if (now > s.expiresAt) {
                endSession(thief, "time-up");
            } else if (!inRange(thief, victim)) {
                endSession(thief, "too-far");
            } else {
                refresh(s, victim);
            }
        }
    }

    private void endSession(Player thief, String msgKey) {
        Session s = sessions.remove(thief.getUniqueId());
        if (s == null) return;
        startCooldown(thief.getUniqueId());
        if (msgKey != null) msg(thief, msgKey, Map.of());
        Bukkit.getScheduler().runTask(this, () -> {
            if (thief.getOpenInventory().getTopInventory().getHolder(false) instanceof VictimHolder) {
                thief.closeInventory();
            }
        });
    }

    private void startCooldown(UUID id) {
        cooldowns.put(id, System.currentTimeMillis() + getConfig().getLong("cooldown-seconds", 10) * 1000L);
    }

    // ---------- Commands ----------

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (!sender.hasPermission("pickpocket.give")) {
            sender.sendMessage(c("&cYou don't have permission."));
            return true;
        }
        if (args.length == 0) {
            sender.sendMessage(c("&eUsage: /pouch <give [player]|reload>"));
            return true;
        }
        switch (args[0].toLowerCase()) {
            case "reload" -> {
                reloadConfig();
                loadBlacklist();
                sender.sendMessage(c("&aConfig reloaded."));
            }
            case "give" -> {
                Player target = null;
                if (args.length >= 2) target = getServer().getPlayerExact(args[1]);
                else if (sender instanceof Player p) target = p;
                if (target == null) {
                    sender.sendMessage(c("&cPlayer not found."));
                    return true;
                }
                target.getInventory().addItem(createPouch());
                sender.sendMessage(c("&aGave a pouch to " + target.getName() + "."));
            }
            default -> sender.sendMessage(c("&eUsage: /pouch <give [player]|reload>"));
        }
        return true;
    }
}
