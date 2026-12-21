package ru.nosmiworld.nosmiauth;

import net.md_5.bungee.api.ChatColor;
import net.milkbowl.vault.economy.Economy;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.OfflinePlayer;
import org.bukkit.boss.BarColor;
import org.bukkit.boss.BarStyle;
import org.bukkit.boss.BossBar;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.player.*;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitRunnable;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class NosmiAuth extends JavaPlugin implements Listener {

    private static final Pattern HEX = Pattern.compile("&#([A-Fa-f0-9]{6})|#([A-Fa-f0-9]{6})");
    private static final String[] RANK_CIRCLES = {
            "&#FFD700&l①", "&#E0E0E0&l②", "&#CD7F32&l③",
            "&7④", "&7⑤", "&7⑥", "&7⑦", "&7⑧", "&7⑨", "&7⑩"
    };

    private final Set<UUID> authenticated = ConcurrentHashMap.newKeySet();
    private final Map<UUID, BossBar> bossBars = new ConcurrentHashMap<>();
    private final Map<UUID, Integer> timers = new ConcurrentHashMap<>();
    private final List<String> cachedBaltop = new CopyOnWriteArrayList<>();

    private File usersFile;
    private volatile FileConfiguration usersConfig = new YamlConfiguration();
    private Economy economy;
    private volatile boolean saveQueued = false;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        setupEconomy();
        Bukkit.getPluginManager().registerEvents(this, this);

        // Асинхронная загрузка базы игроков без фриза запуска
        Bukkit.getScheduler().runTaskAsynchronously(this, this::loadUsersSync);

        // Обновление кэша /baltop каждые 3 минуты (3600 тиков)
        new BukkitRunnable() {
            @Override
            public void run() {
                updateBaltopCache();
            }
        }.runTaskTimerAsynchronously(this, 100L, 3600L);

        // Облегчённый таймер авторизации
        new BukkitRunnable() {
            @Override
            public void run() {
                if (timers.isEmpty()) return;
                int maxTime = getConfig().getInt("auth-timeout", 60);
                String barTemplate = getConfig().getString("bossbar-text", "&cОсталось: {time} сек.");
                String kickMsg = color(getConfig().getString("messages.kick-timeout", "&cВремя вышло!"));

                for (UUID id : new ArrayList<>(timers.keySet())) {
                    Player p = Bukkit.getPlayer(id);
                    if (p == null || !p.isOnline() || authenticated.contains(id)) {
                        timers.remove(id);
                        continue;
                    }
                    int left = timers.getOrDefault(id, maxTime) - 1;
                    if (left <= 0) {
                        p.kickPlayer(kickMsg);
                        continue;
                    }
                    timers.put(id, left);
                    BossBar bar = bossBars.get(id);
                    if (bar != null) {
                        bar.setTitle(color(barTemplate.replace("{time}", String.valueOf(left))));
                        bar.setProgress(Math.max(0.0, Math.min(1.0, (double) left / maxTime)));
                    }
                }
            }
        }.runTaskTimer(this, 20L, 20L);
    }

    @Override
    public void onDisable() {
        for (BossBar bar : bossBars.values()) bar.removeAll();
        bossBars.clear();
        timers.clear();
        saveUsersSync();
    }

    private void updateBaltopCache() {
        if (economy == null) return;
        Set<String> names = new HashSet<>();
        ConfigurationSection sec = usersConfig.getConfigurationSection("users");
        if (sec != null) names.addAll(sec.getKeys(false));
        for (Player online : Bukkit.getOnlinePlayers()) names.add(online.getName());

        List<Map.Entry<String, Double>> list = new ArrayList<>();
        for (String name : names) {
            OfflinePlayer op = Bukkit.getOfflinePlayer(name);
            double bal = economy.getBalance(op);
            if (bal > 0) list.add(new AbstractMap.SimpleEntry<>(op.getName() != null ? op.getName() : name, bal));
        }
        list.sort((a, b) -> Double.compare(b.getValue(), a.getValue()));

        List<String> lines = new ArrayList<>();
        if (list.isEmpty()) {
            lines.add(color(getConfig().getString("baltop.empty", "&cСписок пуст.")));
        } else {
            for (String line : getConfig().getString("baltop.header", "").split("\n")) {
                if (!line.isEmpty()) lines.add(color(line));
            }
            int limit = Math.min(10, list.size());
            String template = getConfig().getString("baltop.line", " {rank} &f{player} &8— &#55FF55{balance}");
            for (int i = 0; i < limit; i++) {
                Map.Entry<String, Double> entry = list.get(i);
                lines.add(color(template
                        .replace("{rank}", RANK_CIRCLES[i])
                        .replace("{player}", entry.getKey())
                        .replace("{balance}", formatBalance(entry.getValue()))));
            }
            for (String line : getConfig().getString("baltop.footer", "").split("\n")) {
                if (!line.isEmpty()) lines.add(color(line));
            }
        }
        cachedBaltop.clear();
        cachedBaltop.addAll(lines);
    }
    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        String name = cmd.getName().toLowerCase();

        if (name.equals("baltop")) {
            if (economy == null) {
                sender.sendMessage(color(getConfig().getString("messages.no-economy", "&cЭкономика не подключена.")));
                return true;
            }
            if (cachedBaltop.isEmpty()) {
                sender.sendMessage(color("&eТоп богачей обновляется, попробуйте через пару секунд..."));
                Bukkit.getScheduler().runTaskAsynchronously(this, this::updateBaltopCache);
                return true;
            }
            for (String line : cachedBaltop) {
                sender.sendMessage(line);
            }
            return true;
        }

        if (!(sender instanceof Player)) {
            sender.sendMessage("Только для игроков!");
            return true;
        }
        Player p = (Player) sender;
        String key = p.getName().toLowerCase();

        if (name.equals("register")) {
            if (authenticated.contains(p.getUniqueId())) {
                p.sendMessage(color(getConfig().getString("messages.already-logged", "&cВы уже вошли в аккаунт.")));
                return true;
            }
            if (usersConfig.contains("users." + key + ".password")) {
                p.sendMessage(color(getConfig().getString("messages.already-registered", "&cАккаунт уже зарегистрирован! Введите /login <пароль>")));
                return true;
            }
            int min = getConfig().getInt("min-password-length", 4);
            int max = getConfig().getInt("max-password-length", 24);
            if (args.length < 2 || args[0].length() < min || args[0].length() > max) {
                p.sendMessage(color(getConfig().getString("messages.invalid-password-length", "&cДлина пароля от {min} до {max} символов!")
                        .replace("{min}", String.valueOf(min)).replace("{max}", String.valueOf(max))));
                return true;
            }
            if (!args[0].equals(args[1])) {
                p.sendMessage(color(getConfig().getString("messages.passwords-not-match", "&cПароли не совпадают!")));
                return true;
            }

            usersConfig.set("users." + key + ".password", hash(args[0]));
            usersConfig.set("users." + key + ".ip", getIp(p));
            usersConfig.set("users." + key + ".signature", getDeviceSignature(p));
            usersConfig.set("users." + key + ".last-login", System.currentTimeMillis());
            saveUsersAsync();

            completeAuth(p);
            p.sendMessage(color(getConfig().getString("messages.register-success", "&aВы успешно зарегистрировались!")));
            return true;
        }

        if (name.equals("login")) {
            if (authenticated.contains(p.getUniqueId())) {
                p.sendMessage(color(getConfig().getString("messages.already-logged", "&cВы уже вошли в аккаунт.")));
                return true;
            }
            if (!usersConfig.contains("users." + key + ".password")) {
                p.sendMessage(color(getConfig().getString("messages.not-registered", "&cВы не зарегистрированы! Введите /reg <пароль> <пароль>")));
                return true;
            }
            if (args.length < 1) {
                p.sendMessage(color(getConfig().getString("messages.login-prompt", "&eВведите: /login <пароль>")));
                return true;
            }
            String savedHash = usersConfig.getString("users." + key + ".password", "");
            if (!savedHash.equals(hash(args[0]))) {
                p.sendMessage(color(getConfig().getString("messages.wrong-password", "&cНеверный пароль!")));
                return true;
            }

            usersConfig.set("users." + key + ".ip", getIp(p));
            usersConfig.set("users." + key + ".signature", getDeviceSignature(p));
            usersConfig.set("users." + key + ".last-login", System.currentTimeMillis());
            saveUsersAsync();

            completeAuth(p);
            p.sendMessage(color(getConfig().getString("messages.login-success", "&aУспешный вход!")));
            return true;
        }

        if (name.equals("changepassword")) {
            if (!authenticated.contains(p.getUniqueId())) return true;
            if (args.length < 2) {
                p.sendMessage(color(getConfig().getString("messages.changepass-usage", "&cИспользование: /changepassword <старый> <новый>")));
                return true;
            }
            String savedHash = usersConfig.getString("users." + key + ".password", "");
            if (!savedHash.equals(hash(args[0]))) {
                p.sendMessage(color(getConfig().getString("messages.wrong-password", "&cНеверный старый пароль!")));
                return true;
            }
            int min = getConfig().getInt("min-password-length", 4);
            int max = getConfig().getInt("max-password-length", 24);
            if (args[1].length() < min || args[1].length() > max) {
                p.sendMessage(color(getConfig().getString("messages.invalid-password-length", "&cДлина пароля от {min} до {max} символов!")
                        .replace("{min}", String.valueOf(min)).replace("{max}", String.valueOf(max))));
                return true;
            }
            usersConfig.set("users." + key + ".password", hash(args[1]));
            saveUsersAsync();
            p.sendMessage(color(getConfig().getString("messages.changepass-success", "&aПароль успешно изменён!")));
            return true;
        }

        if (name.equals("logout")) {
            if (!authenticated.contains(p.getUniqueId())) return true;
            usersConfig.set("users." + key + ".last-login", 0L);
            saveUsersAsync();
            authenticated.remove(p.getUniqueId());
            startAuthProcess(p);
            p.sendMessage(color(getConfig().getString("messages.logout-success", "&eВы вышли из сессии.")));
            return true;
        }

        return false;
    }
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        String key = p.getName().toLowerCase();
        long sessionTimeout = getConfig().getLong("session-timeout-hours", 12) * 3_600_000L;
        long lastLogin = usersConfig.getLong("users." + key + ".last-login", 0L);
        String savedSig = usersConfig.getString("users." + key + ".signature", "");
        String currentSig = getDeviceSignature(p);

        if (sessionTimeout > 0 && (System.currentTimeMillis() - lastLogin) < sessionTimeout
                && !savedSig.isEmpty() && savedSig.equals(currentSig)) {
            authenticated.add(p.getUniqueId());
            p.sendMessage(color(getConfig().getString("messages.session-restored", "&aСессия восстановлена автоматически!")));
            return;
        }
        startAuthProcess(p);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        UUID id = e.getPlayer().getUniqueId();
        authenticated.remove(id);
        timers.remove(id);
        BossBar bar = bossBars.remove(id);
        if (bar != null) bar.removeAll();
    }

    private void startAuthProcess(Player p) {
        UUID id = p.getUniqueId();
        authenticated.remove(id);
        int maxTime = getConfig().getInt("auth-timeout", 60);
        timers.put(id, maxTime);

        BossBar bar = bossBars.computeIfAbsent(id, k -> {
            BossBar b = Bukkit.createBossBar("", BarColor.RED, BarStyle.SOLID);
            b.addPlayer(p);
            return b;
        });
        bar.setTitle(color(getConfig().getString("bossbar-text", "&cОсталось: {time} сек.").replace("{time}", String.valueOf(maxTime))));
        bar.setProgress(1.0);

        String key = p.getName().toLowerCase();
        boolean reg = usersConfig.contains("users." + key + ".password");
        String title = color(getConfig().getString(reg ? "titles.login.title" : "titles.register.title", "&cАвторизация"));
        String sub = color(getConfig().getString(reg ? "titles.login.subtitle" : "titles.register.subtitle", "&fВведите команду в чат"));
        p.sendTitle(title, sub, 10, maxTime * 20, 10);
        p.sendMessage(color(getConfig().getString(reg ? "messages.login-prompt" : "messages.register-prompt", "&eАвторизуйтесь!")));
    }

    private void completeAuth(Player p) {
        UUID id = p.getUniqueId();
        authenticated.add(id);
        timers.remove(id);
        BossBar bar = bossBars.remove(id);
        if (bar != null) bar.removeAll();
        p.resetTitle();
    }

    private String getDeviceSignature(Player p) {
        String ip = getIp(p);
        String brand = p.getClientBrandName() != null ? p.getClientBrandName() : "unknown";
        int proto = p.getProtocolVersion();
        return ip + "|" + brand + "|" + proto;
    }

    private String getIp(Player p) {
        return p.getAddress() != null ? p.getAddress().getAddress().getHostAddress() : "127.0.0.1";
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent e) {
        if (authenticated.contains(e.getPlayer().getUniqueId())) return;
        Location from = e.getFrom();
        Location to = e.getTo();
        if (to != null && (from.getBlockX() != to.getBlockX() || from.getBlockY() != to.getBlockY() || from.getBlockZ() != to.getBlockZ())) {
            e.setTo(from);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onChat(AsyncPlayerChatEvent e) {
        if (!authenticated.contains(e.getPlayer().getUniqueId())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onCommandPreprocess(PlayerCommandPreprocessEvent e) {
        if (authenticated.contains(e.getPlayer().getUniqueId())) return;
        String cmd = e.getMessage().toLowerCase().split(" ")[0];
        List<String> allowed = Arrays.asList("/reg", "/register", "/l", "/log", "/login");
        if (!allowed.contains(cmd)) {
            e.setCancelled(true);
            e.getPlayer().sendMessage(color(getConfig().getString("messages.not-logged-in", "&cСначала войдите в аккаунт!")));
        }
    }

    @EventHandler public void onBreak(BlockBreakEvent e) { if (!authenticated.contains(e.getPlayer().getUniqueId())) e.setCancelled(true); }
    @EventHandler public void onPlace(BlockPlaceEvent e) { if (!authenticated.contains(e.getPlayer().getUniqueId())) e.setCancelled(true); }
    @EventHandler public void onDrop(PlayerDropItemEvent e) { if (!authenticated.contains(e.getPlayer().getUniqueId())) e.setCancelled(true); }
    @EventHandler public void onClick(InventoryClickEvent e) { if (e.getWhoClicked() instanceof Player p && !authenticated.contains(p.getUniqueId())) e.setCancelled(true); }
    @EventHandler public void onDamage(EntityDamageEvent e) { if (e.getEntity() instanceof Player p && !authenticated.contains(p.getUniqueId())) e.setCancelled(true); }
    @EventHandler public void onAttack(EntityDamageByEntityEvent e) { if (e.getDamager() instanceof Player p && !authenticated.contains(p.getUniqueId())) e.setCancelled(true); }

    private void setupEconomy() {
        if (Bukkit.getPluginManager().getPlugin("Vault") == null) return;
        RegisteredServiceProvider<Economy> rsp = Bukkit.getServicesManager().getRegistration(Economy.class);
        if (rsp != null) economy = rsp.getProvider();
    }

    private String formatBalance(double val) {
        DecimalFormatSymbols sym = new DecimalFormatSymbols(Locale.US);
        sym.setGroupingSeparator('.');
        return new DecimalFormat("#,##0", sym).format(val) + " $";
    }

    private String hash(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] bytes = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : bytes) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return input;
        }
    }

    private String color(String text) {
        if (text == null || text.isEmpty()) return "";
        Matcher m = HEX.matcher(text);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String hex = m.group(1) != null ? m.group(1) : m.group(2);
            m.appendReplacement(sb, ChatColor.of("#" + hex).toString());
        }
        m.appendTail(sb);
        return ChatColor.translateAlternateColorCodes('&', sb.toString());
    }

    private void loadUsersSync() {
        usersFile = new File(getDataFolder(), "users.yml");
        if (!usersFile.exists()) {
            try { getDataFolder().mkdirs(); usersFile.createNewFile(); } catch (IOException ignored) {}
        }
        usersConfig = YamlConfiguration.loadConfiguration(usersFile);
        updateBaltopCache();
    }

    private void saveUsersAsync() {
        if (saveQueued) return;
        saveQueued = true;
        Bukkit.getScheduler().runTaskLaterAsynchronously(this, () -> {
            saveQueued = false;
            saveUsersSync();
        }, 20L);
    }

    private synchronized void saveUsersSync() {
        if (usersFile == null) return;
        try {
            usersConfig.save(usersFile);
        } catch (IOException ignored) {}
    }
}
