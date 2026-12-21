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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class NosmiAuth extends JavaPlugin implements Listener {
    private static final Pattern HEX = Pattern.compile("&#([A-Fa-f0-9]{6})|#([A-Fa-f0-9]{6})");
    private static final String[] RANK_CIRCLES = {
            "&#FFD700&l①",
            "&#E0E0E0&l②",
            "&#CD7F32&l③",
            "&7④", "&7⑤", "&7⑥", "&7⑦", "&7⑧", "&7⑨", "&7⑩"
    };

    private final Set<UUID> authenticated = ConcurrentHashMap.newKeySet();
    private final Map<UUID, BossBar> bossBars = new ConcurrentHashMap<>();
    private final Map<UUID, Integer> timers = new ConcurrentHashMap<>();

    private File usersFile;
    private FileConfiguration usersConfig;
    private Economy economy;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        loadUsers();
        setupEconomy();
        Bukkit.getPluginManager().registerEvents(this, this);

        new BukkitRunnable() {
            @Override
            public void run() {
                int maxTime = getConfig().getInt("auth-timeout", 60);
                for (Player p : Bukkit.getOnlinePlayers()) {
                    UUID id = p.getUniqueId();
                    if (authenticated.contains(id)) continue;

                    int left = timers.getOrDefault(id, maxTime) - 1;
                    if (left <= 0) {
                        p.kickPlayer(color(getConfig().getString("messages.kick-timeout", "&cВремя вышло!")));
                        continue;
                    }
                    timers.put(id, left);

                    BossBar bar = bossBars.get(id);
                    if (bar != null) {
                        bar.setTitle(color(getConfig().getString("bossbar-text", "&cОсталось: {time} сек.")
                                .replace("{time}", String.valueOf(left))));
                        bar.setProgress(Math.max(0.0, Math.min(1.0, (double) left / maxTime)));
                    }

                    boolean reg = isRegistered(p.getName());
                    String t = getConfig().getString(reg ? "titles.login-title" : "titles.register-title", "");
                    String sub = getConfig().getString(reg ? "titles.login-subtitle" : "titles.register-subtitle", "");
                    p.sendTitle(color(t), color(sub), 0, 25, 0);
                }
            }
        }.runTaskTimer(this, 20L, 20L);
    }

    private void setupEconomy() {
        if (getServer().getPluginManager().getPlugin("Vault") == null) return;
        RegisteredServiceProvider<Economy> rsp = getServer().getServicesManager().getRegistration(Economy.class);
        if (rsp != null) economy = rsp.getProvider();
    }

    private String getDeviceSignature(Player p) {
        String ip = p.getAddress() != null ? p.getAddress().getAddress().getHostAddress() : "unknown";
        String brand = p.getClientBrandName() != null ? p.getClientBrandName() : "vanilla";
        return hash(ip + "|" + brand + "|" + p.getProtocolVersion());
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        String key = p.getName().toLowerCase();

        if (isRegistered(p.getName())) {
            long sessionExp = usersConfig.getLong("users." + key + ".session-expires", 0L);
            String savedDevice = usersConfig.getString("users." + key + ".device", "");
            if (System.currentTimeMillis() < sessionExp && savedDevice.equals(getDeviceSignature(p))) {
                authenticated.add(p.getUniqueId());
                p.sendMessage(color(getConfig().getString("messages.session-restored", "&aСессия восстановлена!")));
                return;
            }
        }

        startAuthProcess(p);
    }

    private void startAuthProcess(Player p) {
        UUID id = p.getUniqueId();
        authenticated.remove(id);
        int maxTime = getConfig().getInt("auth-timeout", 60);
        timers.put(id, maxTime);

        BossBar bar = Bukkit.createBossBar(
                color(getConfig().getString("bossbar-text", "&cОсталось: {time} сек.").replace("{time}", String.valueOf(maxTime))),
                BarColor.RED,
                BarStyle.SOLID
        );
        bar.addPlayer(p);
        bossBars.put(id, bar);

        boolean reg = isRegistered(p.getName());
        sendMultiline(p, getConfig().getString(reg ? "messages.login-chat" : "messages.register-chat", ""));
        String t = getConfig().getString(reg ? "titles.login-title" : "titles.register-title", "");
        String sub = getConfig().getString(reg ? "titles.login-subtitle" : "titles.register-subtitle", "");
        p.sendTitle(color(t), color(sub), 5, 40, 5);
    }

    private void completeAuth(Player p) {
        UUID id = p.getUniqueId();
        authenticated.add(id);
        timers.remove(id);

        BossBar bar = bossBars.remove(id);
        if (bar != null) bar.removeAll();

        long hours = getConfig().getLong("session-hours", 12);
        String key = p.getName().toLowerCase();
        usersConfig.set("users." + key + ".session-expires", System.currentTimeMillis() + (hours * 3_600_000L));
        usersConfig.set("users." + key + ".device", getDeviceSignature(p));
        saveUsers();

        p.sendTitle(
                color(getConfig().getString("titles.success-title", "&aУспешный вход!")),
                color(getConfig().getString("titles.success-subtitle", "")),
                5, 40, 10
        );
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        UUID id = e.getPlayer().getUniqueId();
        authenticated.remove(id);
        timers.remove(id);
        BossBar bar = bossBars.remove(id);
        if (bar != null) bar.removeAll();
    }
    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        String name = cmd.getName().toLowerCase();

        if (name.equals("baltop")) {
            if (economy == null) {
                sender.sendMessage(color("&cЭкономика Vault не найдена!"));
                return true;
            }
            Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
                List<Map.Entry<String, Double>> list = new ArrayList<>();
                for (OfflinePlayer op : Bukkit.getOfflinePlayers()) {
                    if (op.getName() == null) continue;
                    double bal = economy.getBalance(op);
                    if (bal > 0) {
                        list.add(new AbstractMap.SimpleEntry<>(op.getName(), bal));
                    }
                }
                list.sort((a, b) -> Double.compare(b.getValue(), a.getValue()));

                if (list.isEmpty()) {
                    sender.sendMessage(color(getConfig().getString("baltop.empty", "&cСписок пуст.")));
                    return;
                }

                String header = getConfig().getString("baltop.header", "");
                for (String line : header.split("\n")) {
                    sender.sendMessage(color(line));
                }

                int limit = Math.min(10, list.size());
                String lineTemplate = getConfig().getString("baltop.line", " {rank} &f{player} &8— &#55FF55{balance}");
                for (int i = 0; i < limit; i++) {
                    Map.Entry<String, Double> entry = list.get(i);
                    String formattedLine = lineTemplate
                            .replace("{rank}", RANK_CIRCLES[i])
                            .replace("{player}", entry.getKey())
                            .replace("{balance}", formatBalance(entry.getValue()));
                    sender.sendMessage(color(formattedLine));
                }

                String footer = getConfig().getString("baltop.footer", "");
                for (String line : footer.split("\n")) {
                    sender.sendMessage(color(line));
                }
            });
            return true;
        }

        if (name.equals("nosmiauth")) {
            if (!sender.hasPermission("nosmiauth.admin")) {
                sender.sendMessage(color("&cНет прав."));
                return true;
            }
            if (args.length == 2 && args[0].equalsIgnoreCase("unregister")) {
                String target = args[1].toLowerCase();
                usersConfig.set("users." + target, null);
                saveUsers();
                sender.sendMessage(color("&aАккаунт &e" + args[1] + " &aудалён."));
                return true;
            }
            reloadConfig();
            sender.sendMessage(color("&aКонфиг NosmiAuth перезагружен!"));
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
                p.sendMessage(color(getConfig().getString("messages.already-logged", "&cВы уже вошли!")));
                return true;
            }
            if (isRegistered(p.getName())) {
                p.sendMessage(color(getConfig().getString("messages.already-registered", "&cУже зарегистрированы!")));
                return true;
            }
            if (args.length < 1) {
                p.sendMessage(color(getConfig().getString("messages.reg-usage", "&c/reg <пароль>")));
                return true;
            }
            String pass = args[0];
            int min = getConfig().getInt("min-password-length", 4);
            int max = getConfig().getInt("max-password-length", 24);
            if (pass.length() < min) {
                p.sendMessage(color(getConfig().getString("messages.pass-short", "&cМинимум {min}").replace("{min}", String.valueOf(min))));
                return true;
            }
            if (pass.length() > max) {
                p.sendMessage(color(getConfig().getString("messages.pass-long", "&cМаксимум {max}").replace("{max}", String.valueOf(max))));
                return true;
            }

            usersConfig.set("users." + key + ".password", hash(pass));
            p.sendMessage(color(getConfig().getString("messages.reg-success", "&aРегистрация успешна!")));
            completeAuth(p);
            return true;
        }

        if (name.equals("login")) {
            if (authenticated.contains(p.getUniqueId())) {
                p.sendMessage(color(getConfig().getString("messages.already-logged", "&cВы уже вошли!")));
                return true;
            }
            if (!isRegistered(p.getName())) {
                p.sendMessage(color(getConfig().getString("messages.not-registered", "&cСначала /reg <пароль>")));
                return true;
            }
            if (args.length < 1) {
                p.sendMessage(color(getConfig().getString("messages.login-usage", "&c/login <пароль>")));
                return true;
            }
            String savedHash = usersConfig.getString("users." + key + ".password", "");
            if (!savedHash.equals(hash(args[0]))) {
                p.sendMessage(color(getConfig().getString("messages.wrong-password", "&cНеверный пароль!")));
                return true;
            }

            p.sendMessage(color(getConfig().getString("messages.login-success", "&aВы вошли!")));
            completeAuth(p);
            return true;
        }

        if (name.equals("changepassword")) {
            if (!authenticated.contains(p.getUniqueId())) return true;
            if (args.length < 2) {
                p.sendMessage(color(getConfig().getString("messages.changepass-usage", "&c/changepass <старый> <новый>")));
                return true;
            }
            String savedHash = usersConfig.getString("users." + key + ".password", "");
            if (!savedHash.equals(hash(args[0]))) {
                p.sendMessage(color(getConfig().getString("messages.wrong-password", "&cНеверный старый пароль!")));
                return true;
            }
            usersConfig.set("users." + key + ".password", hash(args[1]));
            saveUsers();
            p.sendMessage(color(getConfig().getString("messages.changepass-success", "&aПароль изменён!")));
            return true;
        }

        if (name.equals("logout")) {
            if (!authenticated.contains(p.getUniqueId())) return true;
            usersConfig.set("users." + key + ".session-expires", 0L);
            saveUsers();
            p.sendMessage(color(getConfig().getString("messages.logout-success", "&eВы вышли из сессии.")));
            startAuthProcess(p);
            return true;
        }

        return false;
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
    public void onChat(AsyncPlayerChatEvent e) {
        if (!authenticated.contains(e.getPlayer().getUniqueId())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onCommandPreprocess(PlayerCommandPreprocessEvent e) {
        if (authenticated.contains(e.getPlayer().getUniqueId())) return;
        String cmd = e.getMessage().split(" ")[0].toLowerCase();
        if (!cmd.equals("/reg") && !cmd.equals("/register") && !cmd.equals("/l") && !cmd.equals("/log") && !cmd.equals("/login")) {
            e.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onInteract(PlayerInteractEvent e) {
        if (!authenticated.contains(e.getPlayer().getUniqueId())) e.setCancelled(true);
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
    public void onInvClick(InventoryClickEvent e) {
        if (e.getWhoClicked() instanceof Player && !authenticated.contains(e.getWhoClicked().getUniqueId())) {
            e.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onDamage(EntityDamageEvent e) {
        if (e.getEntity() instanceof Player && !authenticated.contains(e.getEntity().getUniqueId())) {
            e.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onAttack(EntityDamageByEntityEvent e) {
        if (e.getDamager() instanceof Player && !authenticated.contains(e.getDamager().getUniqueId())) {
            e.setCancelled(true);
        }
    }

    private boolean isRegistered(String name) {
        return usersConfig.contains("users." + name.toLowerCase() + ".password");
    }

    private String formatBalance(double value) {
        DecimalFormatSymbols symbols = new DecimalFormatSymbols(Locale.US);
        symbols.setGroupingSeparator('.');
        DecimalFormat df = new DecimalFormat("#,##0", symbols);
        return df.format(Math.floor(value));
    }

    private void sendMultiline(Player p, String text) {
        if (text == null || text.isEmpty()) return;
        for (String line : text.split("\n")) {
            p.sendMessage(color(line));
        }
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

    private void loadUsers() {
        usersFile = new File(getDataFolder(), "users.yml");
        if (!usersFile.exists()) {
            try {
                getDataFolder().mkdirs();
                usersFile.createNewFile();
            } catch (IOException ignored) {}
        }
        usersConfig = YamlConfiguration.loadConfiguration(usersFile);
    }

    private void saveUsers() {
        try {
            usersConfig.save(usersFile);
        } catch (IOException ignored) {}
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
}
