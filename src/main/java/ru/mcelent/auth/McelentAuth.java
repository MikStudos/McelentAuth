package ru.mcelent.auth;

import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.*;
import org.bukkit.generator.ChunkGenerator;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public final class McelentAuth extends JavaPlugin implements Listener {
    private final Set<UUID> authenticated = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Integer> attempts = new ConcurrentHashMap<>();
    private final Map<UUID, BukkitTask> titleTasks = new ConcurrentHashMap<>();
    private final Map<UUID, BukkitTask> timeoutTasks = new ConcurrentHashMap<>();
    private final SecureRandom random = new SecureRandom();
    private org.bukkit.configuration.file.YamlConfiguration accounts;
    private org.bukkit.configuration.file.YamlConfiguration ipLocks;
    private java.io.File accountsFile, locksFile;
    private World authWorld;

    @Override public void onEnable() {
        saveDefaultConfig();
        accountsFile = new java.io.File(getDataFolder(), "accounts.yml");
        locksFile = new java.io.File(getDataFolder(), "ip-locks.yml");
        accounts = org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(accountsFile);
        ipLocks = org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(locksFile);
        authWorld = Bukkit.getWorld(getConfig().getString("auth-world", "auth"));
        if (authWorld == null) {
            authWorld = new WorldCreator(getConfig().getString("auth-world", "auth"))
                    .environment(World.Environment.NORMAL).generator(new VoidGenerator()).createWorld();
        }
        if (authWorld == null) {
            getLogger().severe("Не удалось создать мир авторизации!");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        authWorld.setGameRule(GameRule.DO_MOB_SPAWNING, false);
        authWorld.setGameRule(GameRule.DO_WEATHER_CYCLE, false);
        getServer().getPluginManager().registerEvents(this, this);
        Objects.requireNonNull(getCommand("reg")).setExecutor(this);
        Objects.requireNonNull(getCommand("l")).setExecutor(this);
        Objects.requireNonNull(getCommand("changepassword")).setExecutor(this);
        Objects.requireNonNull(getCommand("logout")).setExecutor(this);
        for (Player p : Bukkit.getOnlinePlayers()) beginAuth(p);
        getLogger().info("McelentAuth enabled.");
    }

    @Override public void onDisable() {
        titleTasks.values().forEach(BukkitTask::cancel);
        timeoutTasks.values().forEach(BukkitTask::cancel);
        save(accounts, accountsFile); save(ipLocks, locksFile);
    }

    private void save(org.bukkit.configuration.file.YamlConfiguration data, java.io.File file) {
        try { data.save(file); } catch (Exception e) { getLogger().severe("Не удалось сохранить " + file.getName() + ": " + e.getMessage()); }
    }
    private String color(String s) { return ChatColor.translateAlternateColorCodes('&', s); }
    private void msg(Player p, String s) { p.sendMessage(color("&8[&dMcelent&8] &r" + s)); }
    private String key(Player p) { return p.getUniqueId().toString(); }
    private boolean registered(Player p) { return accounts.contains(key(p) + ".hash"); }

    private void beginAuth(Player p) {
        authenticated.remove(p.getUniqueId());
        attempts.put(p.getUniqueId(), 0);
        p.sendMessage(color(getConfig().getString("messages.join", "&bПривет, добро пожаловать на сервер &dMcelent&b!")));
        Location loc = authLocation();
        p.teleport(loc);
        Block floor = authWorld.getBlockAt(loc.getBlockX(), loc.getBlockY() - 1, loc.getBlockZ());
        floor.setType(Material.BARRIER, false);
        startTitle(p);
        BukkitTask old = timeoutTasks.remove(p.getUniqueId());
        if (old != null) old.cancel();
        int seconds = Math.max(10, getConfig().getInt("login-timeout-seconds", 60));
        timeoutTasks.put(p.getUniqueId(), Bukkit.getScheduler().runTaskLater(this, () -> {
            if (!authenticated.contains(p.getUniqueId()) && p.isOnline()) p.kickPlayer(color("&cВремя авторизации истекло."));
        }, seconds * 20L));
    }

    private Location authLocation() {
        return new Location(authWorld,
                getConfig().getDouble("auth-spawn.x", 0.5),
                getConfig().getDouble("auth-spawn.y", 100.0),
                getConfig().getDouble("auth-spawn.z", 0.5),
                (float)getConfig().getDouble("auth-spawn.yaw", 0),
                (float)getConfig().getDouble("auth-spawn.pitch", 0));
    }

    private void startTitle(Player p) {
        BukkitTask task = Bukkit.getScheduler().runTaskTimer(this, () -> {
            if (!p.isOnline() || authenticated.contains(p.getUniqueId())) {
                BukkitTask t = titleTasks.remove(p.getUniqueId()); if (t != null) t.cancel(); return;
            }
            boolean reg = !registered(p);
            p.sendTitle(color(reg ? "&dРегистрация" : "&dВход на Mcelent"),
                    color(reg ? "&f/reg пароль пароль" : "&f/l пароль"), 0, 30, 5);
        }, 0L, Math.max(20, getConfig().getLong("title-refresh-ticks", 40)));
        titleTasks.put(p.getUniqueId(), task);
    }

    private void finishAuth(Player p, boolean justRegistered) {
        authenticated.add(p.getUniqueId());
        BukkitTask t = titleTasks.remove(p.getUniqueId()); if (t != null) t.cancel();
        t = timeoutTasks.remove(p.getUniqueId()); if (t != null) t.cancel();
        attempts.remove(p.getUniqueId());
        World lobby = Bukkit.getWorld(getConfig().getString("lobby-world", "lobby"));
        if (lobby == null) {
            msg(p, "&cМир lobby не найден. Создай/загрузи мир lobby и выполни вход снова.");
            authenticated.remove(p.getUniqueId());
            startTitle(p);
            return;
        }
        if (justRegistered) p.sendTitle(color("&dДобро пожаловать"), color("&fна &dMcelent"), 10, 70, 20);
        p.teleport(lobby.getSpawnLocation());
        msg(p, "&aАвторизация успешна!");
        if (justRegistered) Bukkit.broadcastMessage(color("&dДобро пожаловать на Mcelent, &f" + p.getName() + "&d!"));
    }

    private String ipHash(Player p) {
        try {
            InetAddress address = p.getAddress() == null ? null : p.getAddress().getAddress();
            if (address == null) return "unknown";
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(address.getAddress());
            return HexFormat.of().formatHex(digest);
        } catch (Exception e) { return "unknown"; }
    }
    private long lockUntil(Player p) { return ipLocks.getLong(ipHash(p), 0L); }
    private void lockIp(Player p) {
        ipLocks.set(ipHash(p), System.currentTimeMillis() + getConfig().getLong("ip-lock-seconds", 300) * 1000L);
        save(ipLocks, locksFile);
    }

    private String hash(char[] password, byte[] salt) throws Exception {
        PBEKeySpec spec = new PBEKeySpec(password, salt, 120000, 256);
        try { return Base64.getEncoder().encodeToString(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded()); }
        finally { spec.clearPassword(); }
    }
    private byte[] newSalt() { byte[] salt = new byte[16]; random.nextBytes(salt); return salt; }
    private boolean checkPassword(String path, String password) {
        try {
            byte[] salt = Base64.getDecoder().decode(accounts.getString(path + ".salt", ""));
            byte[] expected = Base64.getDecoder().decode(accounts.getString(path + ".hash", ""));
            byte[] actual = Base64.getDecoder().decode(hash(password.toCharArray(), salt));
            return MessageDigest.isEqual(expected, actual);
        } catch (Exception e) { return false; }
    }
    private boolean failAttempt(Player p) {
        int count = attempts.merge(p.getUniqueId(), 1, Integer::sum);
        int max = getConfig().getInt("max-password-attempts", 5);
        if (count >= max) {
            lockIp(p);
            p.kickPlayer(color("&cСлишком много неверных паролей. IP заблокирован на 5 минут."));
            return true;
        }
        msg(p, "&cНеверный пароль. Попытка " + count + "/" + max + ".");
        return false;
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player p)) { sender.sendMessage("Только игрок может использовать эту команду."); return true; }
        String cmd = command.getName().toLowerCase(Locale.ROOT);
        String id = key(p);
        switch (cmd) {
            case "reg" -> {
                if (authenticated.contains(p.getUniqueId())) { msg(p, "&cТы уже вошёл в аккаунт."); return true; }
                if (registered(p)) { msg(p, "&cАккаунт уже зарегистрирован. Используй /l пароль."); return true; }
                if (args.length != 2 || !args[0].equals(args[1])) { msg(p, "&eИспользование: /reg пароль пароль"); return true; }
                if (args[0].length() < getConfig().getInt("min-password-length", 6)) { msg(p, "&cПароль должен содержать минимум 6 символов."); return true; }
                try {
                    byte[] salt = newSalt();
                    accounts.set(id + ".salt", Base64.getEncoder().encodeToString(salt));
                    accounts.set(id + ".hash", hash(args[0].toCharArray(), salt));
                    save(accounts, accountsFile);
                    finishAuth(p, true);
                } catch (Exception e) { msg(p, "&cОшибка сохранения аккаунта."); getLogger().severe(e.getMessage()); }
                return true;
            }
            case "l" -> {
                if (authenticated.contains(p.getUniqueId())) { msg(p, "&cТы уже вошёл."); return true; }
                if (!registered(p)) { msg(p, "&cСначала зарегистрируйся: /reg пароль пароль"); return true; }
                if (args.length != 1) { msg(p, "&eИспользование: /l пароль"); return true; }
                if (!checkPassword(id, args[0])) { failAttempt(p); return true; }
                finishAuth(p, false); return true;
            }
            case "changepassword" -> {
                if (!authenticated.contains(p.getUniqueId())) { msg(p, "&cСначала войди в аккаунт."); return true; }
                if (args.length != 2) { msg(p, "&eИспользование: /changepassword старый новый"); return true; }
                if (!checkPassword(id, args[0])) { msg(p, "&cСтарый пароль неверный."); return true; }
                if (args[1].length() < getConfig().getInt("min-password-length", 6)) { msg(p, "&cНовый пароль слишком короткий."); return true; }
                try {
                    byte[] salt = newSalt();
                    accounts.set(id + ".salt", Base64.getEncoder().encodeToString(salt));
                    accounts.set(id + ".hash", hash(args[1].toCharArray(), salt));
                    save(accounts, accountsFile); msg(p, "&aПароль успешно изменён.");
                } catch (Exception e) { msg(p, "&cНе удалось изменить пароль."); }
                return true;
            }
            case "logout" -> {
                if (!authenticated.remove(p.getUniqueId())) { msg(p, "&cТы ещё не вошёл."); return true; }
                beginAuth(p); msg(p, "&eТы вышел из аккаунта. Используй /l пароль."); return true;
            }
        }
        return false;
    }

    @EventHandler public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        Bukkit.getScheduler().runTask(this, () -> {
            if (!p.isOnline()) return;
            long until = lockUntil(p);
            if (until > System.currentTimeMillis()) {
                p.kickPlayer(color("&cВход временно заблокирован. Осталось " + Math.max(1, (until-System.currentTimeMillis()+999)/1000) + " сек."));
                return;
            }
            if (until != 0) { ipLocks.set(ipHash(p), null); save(ipLocks, locksFile); }
            beginAuth(p);
        });
    }
    @EventHandler public void onQuit(PlayerQuitEvent e) {
        UUID id = e.getPlayer().getUniqueId();
        authenticated.remove(id); attempts.remove(id);
        BukkitTask t = titleTasks.remove(id); if (t != null) t.cancel();
        t = timeoutTasks.remove(id); if (t != null) t.cancel();
    }
    @EventHandler public void onMove(PlayerMoveEvent e) {
        if (authenticated.contains(e.getPlayer().getUniqueId())) return;
        if (e.getFrom().getX() != e.getTo().getX() || e.getFrom().getY() != e.getTo().getY() || e.getFrom().getZ() != e.getTo().getZ()) e.setTo(e.getFrom());
    }
    @EventHandler public void onCommandPreprocess(PlayerCommandPreprocessEvent e) {
        if (authenticated.contains(e.getPlayer().getUniqueId())) return;
        String m = e.getMessage().toLowerCase(Locale.ROOT);
        if (!(m.startsWith("/reg ") || m.startsWith("/l ") || m.startsWith("/changepassword ") || m.equals("/logout"))) {
            e.setCancelled(true); msg(e.getPlayer(), "&cСначала зарегистрируйся или войди.");
        }
    }
    @EventHandler public void onInteract(PlayerInteractEvent e) { if (!authenticated.contains(e.getPlayer().getUniqueId())) e.setCancelled(true); }
    @EventHandler public void onBreak(BlockBreakEvent e) { if (!authenticated.contains(e.getPlayer().getUniqueId())) e.setCancelled(true); }
    @EventHandler public void onPlace(BlockPlaceEvent e) { if (!authenticated.contains(e.getPlayer().getUniqueId())) e.setCancelled(true); }
    @EventHandler public void onDrop(PlayerDropItemEvent e) { if (!authenticated.contains(e.getPlayer().getUniqueId())) e.setCancelled(true); }
    @EventHandler public void onPickup(EntityPickupItemEvent e) { if (e.getEntity() instanceof Player p && !authenticated.contains(p.getUniqueId())) e.setCancelled(true); }
    @EventHandler public void onDamage(EntityDamageEvent e) { if (e.getEntity() instanceof Player p && !authenticated.contains(p.getUniqueId())) e.setCancelled(true); }
    @EventHandler public void onInventory(InventoryOpenEvent e) { if (e.getPlayer() instanceof Player p && !authenticated.contains(p.getUniqueId())) e.setCancelled(true); }
    @EventHandler public void onChat(AsyncPlayerChatEvent e) { if (!authenticated.contains(e.getPlayer().getUniqueId())) e.setCancelled(true); }
    @EventHandler public void onWorldChange(PlayerChangedWorldEvent e) {
        if (!authenticated.contains(e.getPlayer().getUniqueId()) && e.getPlayer().getWorld() != authWorld) e.getPlayer().teleport(authLocation());
    }

    private static final class VoidGenerator extends ChunkGenerator {
        @Override public ChunkData generateChunkData(World world, Random random, int x, int z, BiomeGrid biome) {
            return createChunkData(world);
        }
        @Override public boolean shouldGenerateNoise() { return false; }
        @Override public boolean shouldGenerateSurface() { return false; }
        @Override public boolean shouldGenerateCaves() { return false; }
        @Override public boolean shouldGenerateDecorations() { return false; }
        @Override public boolean shouldGenerateMobs() { return false; }
        @Override public boolean shouldGenerateStructures() { return false; }
    }
}
