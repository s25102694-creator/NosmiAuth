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

        // Облегчённый таймер авторизации с обновлением экрана (Title)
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

                    // Поддерживаем Title на экране с нужной подсказкой
                    sendAuthTitle(p);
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
        String usedLabel = label.toLowerCase();
        if (usedLabel.contains(":")) {
            usedLabel = usedLabel.substring(usedLabel.indexOf(":") + 1);
        }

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

        // Обработка /register, /reg, /рег
        if (name.equals("register") || usedLabel.equals("reg") || usedLabel.equals("рег")) {
            if (authenticated.contains(p.getUniqueId())) {
                p.sendMessage(color(getConfig().getString("messages.already-logged", "&cВы уже вошли в аккаунт.")));
                return true;
            }
            if (usersConfig.contains("users." + key + ".password")) {
                p.sendMessage(color("&#FFB700Аккаунт уже зарегистрирован! Введите &#FFD700&l/l (пароль)"));
                return true;
            }
            int min = getConfig().getInt("min-password-length", 4);
            int max = getConfig().getInt("max-password-length", 24);
            if (args.length < 1 || args[0].length() < min || args[0].length() > max) {
                p.sendMessage(color("&#FF5555Длина пароля от " + min + " до " + max + " символов! Используйте: &#FFD700/reg (пароль)"));
                return true;
            }
            // Если игрок ввел 2 аргумента, проверяем совпадение; если 1 аргумент — сразу регистрируем
            if (args.length >= 2 && !args[0].equals(args[1])) {
                p.sendMessage(color(getConfig().getString("messages.passwords-not-match", "&cПароли не совпадают!")));
                return true;
            }
            usersConfig.set("users." + key + ".password", hash(args[0]));
            usersConfig.set("users." + key + ".ip", getIp(p));
            usersConfig.set("users." + key + ".signature", getDeviceSignature(p));
            usersConfig.set("users." + key + ".last-login", System.currentTimeMillis());
            saveUsersAsync();

            completeAuth(p);
            sendSuccessBox(p, "РЕГИСТРАЦИЯ УСПЕШНА!", "Добро пожаловать на &#FFD700&lNosmiWorld&#FFF3B0!");
            return true;
        }

        // Обработка /login, /l, /log, /логин
        if (name.equals("login") || usedLabel.equals("l") || usedLabel.equals("log") || usedLabel.equals("логин")) {
            if (authenticated.contains(p.getUniqueId())) {
                p.sendMessage(color(getConfig().getString("messages.already-logged", "&cВы уже вошли в аккаунт.")));
                return true;
            }
            if (!usersConfig.contains("users." + key + ".password")) {
                p.sendMessage(color("&#FFB700Вы не зарегистрированы! Введите &#FFD700&l/reg (пароль)"));
                return true;
            }
            if (args.length < 1) {
                p.sendMessage(color("&#FFB700Введите: &#FFD700&l/l (пароль)"));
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
            sendSuccessBox(p, "УСПЕШНЫЙ ВХОД!", "Приятной игры на &#FFD700&lNosmiWorld&#FFF3B0!");
            return true;
        }
        // Обработка /changepassword
        if (name.equals("changepassword")) {
            if (!authenticated.contains(p.getUniqueId())) {
                sendAuthPrompt(p);
                return true;
            }
            if (args.length < 2) {
                p.sendMessage(color(getConfig().getString("messages.changepass-usage", "&cИспользование: /changepassword (старый) (новый)")));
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
                p.sendMessage(color("&cНовый пароль должен быть от " + min + " до " + max + " символов!"));
                return true;
            }
            usersConfig.set("users." + key + ".password", hash(args[1]));
            saveUsersAsync();
            p.sendMessage(color(getConfig().getString("messages.password-changed", "&aПароль успешно изменён!")));
            return true;
        }

        // Обработка /logout
        if (name.equals("logout")) {
            if (!authenticated.contains(p.getUniqueId())) {
                sendAuthPrompt(p);
                return true;
            }
            authenticated.remove(p.getUniqueId());
            usersConfig.set("users." + key + ".last-login", 0L);
            saveUsersAsync();
            startAuthSession(p);
            return true;
        }

        return true;
    }

    private void startAuthSession(Player p) {
        UUID id = p.getUniqueId();
        authenticated.remove(id);
        int maxTime = getConfig().getInt("auth-timeout", 60);
        timers.put(id, maxTime);

        BossBar oldBar = bossBars.remove(id);
        if (oldBar != null) oldBar.removeAll();

        String barText = color(getConfig().getString("bossbar-text", "&cОсталось: {time} сек.")
                .replace("{time}", String.valueOf(maxTime)));
        BossBar bar = Bukkit.createBossBar(barText, BarColor.YELLOW, BarStyle.SOLID);
        bar.setProgress(1.0);
        bar.addPlayer(p);
        bossBars.put(id, bar);

        sendAuthPrompt(p);
    }

    private void completeAuth(Player p) {
        UUID id = p.getUniqueId();
        authenticated.add(id);
        timers.remove(id);

        BossBar bar = bossBars.remove(id);
        if (bar != null) bar.removeAll();

        p.sendTitle("", "", 0, 5, 5);
    }

    // Вывод красивой золотой RGB-рамки в чат + Title на экран
    private void sendAuthPrompt(Player p) {
        boolean isRegistered = usersConfig.contains("users." + p.getName().toLowerCase() + ".password");
        sendAuthTitle(p);

        p.sendMessage(color("&#FFB700╔════════════════════════════════════╗"));
        p.sendMessage(color("&#FFC300║      &#FFD700&lNOSMIWORLD &8| &#FFF3B0АВТОРИЗАЦИЯ      &#FFC300║"));
        p.sendMessage(color("&#FFD000║                                    &#FFD000║"));
        if (isRegistered) {
            p.sendMessage(color("&#FFD700║  &#FFF3B0Аккаунт найден! Введите в чат:   &#FFD700║"));
            p.sendMessage(color("&#FFE033║  &#FFB700➔ &#FFD700&l/l (пароль)                    &#FFE033║"));
        } else {
            p.sendMessage(color("&#FFD700║  &#FFF3B0Создайте аккаунт командой:      &#FFD700║"));
            p.sendMessage(color("&#FFE033║  &#FFB700➔ &#FFD700&l/reg (пароль)                  &#FFE033║"));
        }
        p.sendMessage(color("&#FFEA66╚════════════════════════════════════╝"));
    }

    // Вывод надписи на экран (Title)
    private void sendAuthTitle(Player p) {
        boolean isRegistered = usersConfig.contains("users." + p.getName().toLowerCase() + ".password");
        String mainTitle = isRegistered ? "&#FFB700&lВХОД В АККАУНТ" : "&#FFB700&lРЕГИСТРАЦИЯ";
        String subTitle = isRegistered ? "&#FFF3B0Введите: &#FFD700/l (пароль)" : "&#FFF3B0Введите: &#FFD700/reg (пароль)";
        p.sendTitle(color(mainTitle), color(subTitle), 0, 35, 5);
    }

    // Красивая рамка при успешном входе или регистрации
    private void sendSuccessBox(Player p, String header, String text) {
        p.sendMessage(color("&#FFB700╔════════════════════════════════════╗"));
        p.sendMessage(color("&#FFC300║      &#FFD700&l" + header + "          &#FFC300║"));
        p.sendMessage(color("&#FFD700║  &#FFF3B0" + text + "   &#FFD700║"));
        p.sendMessage(color("&#FFEA66╚════════════════════════════════════╝"));
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        String key = p.getName().toLowerCase();

        if (usersConfig.contains("users." + key + ".password")) {
            long sessionTime = getConfig().getLong("session-timeout-minutes", 60) * 60_000L;
            long lastLogin = usersConfig.getLong("users." + key + ".last-login", 0L);
            String savedIp = usersConfig.getString("users." + key + ".ip", "");
            String savedSig = usersConfig.getString("users." + key + ".signature", "");

            if (sessionTime > 0
                    && (System.currentTimeMillis() - lastLogin) < sessionTime
                    && savedIp.equals(getIp(p))
                    && savedSig.equals(getDeviceSignature(p))) {
                authenticated.add(p.getUniqueId());
                sendSuccessBox(p, "СЕССИЯ ВОССТАНОВЛЕНА", "Вы вошли автоматически! Удачной игры!");
                return;
            }
        }
        startAuthSession(p);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        UUID id = e.getPlayer().getUniqueId();
        authenticated.remove(id);
        timers.remove(id);
        BossBar bar = bossBars.remove(id);
        if (bar != null) bar.removeAll();
    }

    // Разрешаем только /register, /reg, /рег и /login, /l, /log, /логин до авторизации
    @EventHandler(priority = EventPriority.LOWEST)
    public void onCommandPreprocess(PlayerCommandPreprocessEvent e) {
        Player p = e.getPlayer();
        if (authenticated.contains(p.getUniqueId())) return;

        String rawCmd = e.getMessage().split(" ")[0].toLowerCase();
        if (rawCmd.contains(":")) {
            rawCmd = "/" + rawCmd.substring(rawCmd.indexOf(":") + 1);
        }

        List<String> allowed = Arrays.asList(
                "/register", "/reg", "/рег",
                "/login", "/l", "/log", "/логин"
        );

        if (!allowed.contains(rawCmd)) {
            e.setCancelled(true);
            sendAuthPrompt(p);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onChat(AsyncPlayerChatEvent e) {
        if (!authenticated.contains(e.getPlayer().getUniqueId())) {
            e.setCancelled(true);
            Bukkit.getScheduler().runTask(this, () -> sendAuthPrompt(e.getPlayer()));
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onMove(PlayerMoveEvent e) {
        if (authenticated.contains(e.getPlayer().getUniqueId())) return;
        Location from = e.getFrom();
        Location to = e.getTo();
        if (to != null && (from.getX() != to.getX() || from.getY() != to.getY() || from.getZ() != to.getZ())) {
            e.setTo(from);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onBreak(BlockBreakEvent e) {
        if (!authenticated.contains(e.getPlayer().getUniqueId())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onPlace(BlockPlaceEvent e) {
        if (!authenticated.contains(e.getPlayer().getUniqueId())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onDrop(PlayerDropItemEvent e) {
        if (!authenticated.contains(e.getPlayer().getUniqueId())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onPickup(PlayerAttemptPickupItemEvent e) {
        if (!authenticated.contains(e.getPlayer().getUniqueId())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onInventoryClick(InventoryClickEvent e) {
        if (e.getWhoClicked() instanceof Player && !authenticated.contains(e.getWhoClicked().getUniqueId())) {
            e.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onInteract(PlayerInteractEvent e) {
        if (!authenticated.contains(e.getPlayer().getUniqueId())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onDamage(EntityDamageEvent e) {
        if (e.getEntity() instanceof Player && !authenticated.contains(e.getEntity().getUniqueId())) {
            e.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onDamageByEntity(EntityDamageByEntityEvent e) {
        if (e.getDamager() instanceof Player && !authenticated.contains(e.getDamager().getUniqueId())) {
            e.setCancelled(true);
        }
    }

    private void setupEconomy() {
        if (Bukkit.getPluginManager().getPlugin("Vault") == null) return;
        RegisteredServiceProvider<Economy> rsp = Bukkit.getServicesManager().getRegistration(Economy.class);
        if (rsp != null) economy = rsp.getProvider();
    }

    private synchronized void loadUsersSync() {
        usersFile = new File(getDataFolder(), "users.yml");
        if (!usersFile.exists()) {
            usersFile.getParentFile().mkdirs();
            try {
                usersFile.createNewFile();
            } catch (IOException ignored) {
            }
        }
        usersConfig = YamlConfiguration.loadConfiguration(usersFile);
    }

    private void saveUsersAsync() {
        if (saveQueued) return;
        saveQueued = true;
        Bukkit.getScheduler().runTaskLaterAsynchronously(this, () -> {
            saveQueued = false;
            saveUsersSync();
        }, 40L);
    }

    private synchronized void saveUsersSync() {
        if (usersFile == null) return;
        try {
            usersConfig.save(usersFile);
        } catch (IOException e) {
            getLogger().warning("Не удалось сохранить users.yml: " + e.getMessage());
        }
    }

    private String getIp(Player p) {
        return p.getAddress() != null && p.getAddress().getAddress() != null
                ? p.getAddress().getAddress().getHostAddress()
                : "unknown";
    }

    private String getDeviceSignature(Player p) {
        String brand = p.getClientBrandName() != null ? p.getClientBrandName() : "vanilla";
        return brand + ":" + p.getProtocolVersion();
    }

    private String hash(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] bytes = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : bytes) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(input.hashCode());
        }
    }

    private String formatBalance(double value) {
        DecimalFormatSymbols symbols = new DecimalFormatSymbols(Locale.US);
        symbols.setGroupingSeparator(' ');
        DecimalFormat df = new DecimalFormat("#,##0.##", symbols);
        return df.format(value);
    }

    private String color(String text) {
        if (text == null) return "";
        Matcher matcher = HEX.matcher(text);
        StringBuffer buffer = new StringBuffer();
        while (matcher.find()) {
            String hex = matcher.group(1) != null ? matcher.group(1) : matcher.group(2);
            matcher.appendReplacement(buffer, ChatColor.of("#" + hex).toString());
        }
        matcher.appendTail(buffer);
        return ChatColor.translateAlternateColorCodes('&', buffer.toString());
    }
}
