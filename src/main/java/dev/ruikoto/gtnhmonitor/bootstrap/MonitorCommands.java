package dev.ruikoto.gtnhmonitor.bootstrap;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Function;

import net.minecraft.command.CommandBase;
import net.minecraft.command.ICommandSender;
import net.minecraft.command.WrongUsageException;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.ChatComponentText;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonParseException;
import com.google.gson.JsonPrimitive;

import dev.ruikoto.gtnhmonitor.auth.DashboardAuth;
import dev.ruikoto.gtnhmonitor.qq.QqService;

/** 监控指令的角色由游戏身份和独立管理员名单决定。 */
final class MonitorCommands extends CommandBase {

    private final MinecraftServer server;
    private final MonitorRuntime runtime;
    private final MachineTeleport teleports;
    private final ConcurrentLinkedQueue<Runnable> replies = new ConcurrentLinkedQueue<>();

    MonitorCommands(MinecraftServer server, MonitorRuntime runtime, MachineTeleport teleports) {
        this.server = server;
        this.runtime = runtime;
        this.teleports = teleports;
    }

    @Override
    public String getCommandName() { return "gtnhmonitor"; }

    @Override
    public List<String> getCommandAliases() { return Collections.singletonList("gtmon"); }

    @Override
    public String getCommandUsage(ICommandSender sender) { return "/gtmon help"; }

    @Override
    public boolean canCommandSenderUseCommand(ICommandSender sender) {
        return sender == server || (sender instanceof EntityPlayerMP && server.isServerInOnlineMode());
    }

    @Override
    public void processCommand(ICommandSender sender, String[] args) {
        if (!canCommandSenderUseCommand(sender)) return;
        UUID player = sender == server ? null : ((EntityPlayerMP) sender).getUniqueID();
        try {
            if (args.length == 0 || "help".equals(args[0])) {
                reply(sender, "玩家指令：/gtmon account bind <绑定码>，/gtmon qq <bind|status|unbind>，/gtmon tp <机器 UUID>");
                if (isAdmin(player)) reply(sender, "管理指令：/gtmon <status|reload|config|coverage|web|storage|qq>");
                if (player == null) reply(sender, "控制台专用：/gtmon admin <grant|revoke|list> [UUID]，/gtmon account reset <用户名>");
                return;
            }
            if ("account".equals(args[0])) {
                if (args.length == 3 && "bind".equals(args[1]) && player != null) {
                    boolean confirmed = runtime.auth().confirm(args[2], player, sender.getCommandSenderName());
                    reply(sender, confirmed ? "身份已确认，请返回网页完成绑定" : "绑定码无效、已使用或已过期");
                } else if (args.length == 3 && "reset".equals(args[1]) && sender == server) {
                    complete(sender, runtime.write(sql -> runtime.auth().issueReset(sql, args[2])),
                        code -> "请私下交给该用户，重置码 15 分钟内有效：" + code);
                } else {
                    throw new WrongUsageException(player == null ? "/gtmon account reset <用户名>" : "/gtmon account bind <码>");
                }
                return;
            }
            if ("qq".equals(args[0]) && args.length > 1) {
                qq(sender, player, args);
                return;
            }
            if ("tp".equals(args[0])) {
                requirePlayer(player);
                if (args.length != 2) throw new WrongUsageException("/gtmon tp <机器 UUID>");
                UUID machine;
                try {
                    machine = UUID.fromString(args[1]);
                } catch (IllegalArgumentException ex) {
                    throw new IllegalArgumentException("机器 UUID 无效，请在网页复制传送指令", ex);
                }
                teleports.command((EntityPlayerMP) sender, runtime, machine);
                reply(sender, "已传送到机器附近");
                return;
            }
            requireAdmin(player);
            switch (args[0]) {
                case "status":
                    reply(sender, runtime.status() + "，机器 " + runtime.live().size() + "，QQ " + runtime.qq().health().state);
                    dev.ruikoto.gtnhmonitor.gt.MachineTracker.SampleStats sampling = runtime.samplingStats();
                    if (sampling != null) {
                        reply(sender, String.format(java.util.Locale.ROOT,
                            "已加载 %d 台，等待发现 %d，采集 P95 %.3f ms/tick，P99 %.3f ms/tick",
                            sampling.machines, sampling.awaitingDiscovery, sampling.p95Nanos / 1e6,
                            sampling.p99Nanos / 1e6));
                    }
                    if (runtime.storageError() != null) reply(sender, runtime.storageError());
                    break;
                case "reload":
                    complete(sender, runtime.reload(player, () -> isAdmin(player)), Function.identity());
                    break;
                case "config":
                    config(sender, player, args);
                    break;
                case "coverage":
                    reply(sender, "已注册 GT 型号 " + runtime.coverage().size() + " 个，详细适配能力可在管理 API 查看");
                    break;
                case "web":
                    if (args.length != 2 || !"restart".equals(args[1])) throw new WrongUsageException("/gtmon web restart");
                    complete(sender, runtime.restartWeb(player, () -> isAdmin(player)), Function.identity());
                    break;
                case "storage":
                    if (args.length != 2 || !"backup".equals(args[1])) throw new WrongUsageException("/gtmon storage backup");
                    complete(sender, runtime.backup(player, () -> isAdmin(player)), path -> "已生成 " + path.getFileName());
                    break;
                case "admin":
                    if (sender != server) throw new IllegalArgumentException("授权管理只允许真实服务器控制台使用");
                    manageAdmins(sender, args);
                    break;
                default: throw new WrongUsageException(getCommandUsage(sender));
            }
        } catch (IllegalArgumentException ex) {
            reply(sender, ex.getMessage());
        }
    }

    private void qq(ICommandSender sender, UUID player, String[] args) {
        switch (args[1]) {
            case "bind":
                requirePlayer(player);
                complete(sender, runtime.qq().bindingCode(player), code -> "请在 QQ 私聊机器人：/绑定 " + code);
                break;
            case "status":
                requirePlayer(player);
                complete(sender, runtime.qq().binding(player), value -> value.bound
                    ? "当前 QQ 已绑定：" + value.maskedOpenId : "尚未绑定 QQ");
                break;
            case "unbind":
                requirePlayer(player);
                complete(sender, runtime.qq().unbind(player), changed -> changed ? "QQ 绑定已解除" : "尚未绑定 QQ");
                break;
            case "group-code":
                requireAdmin(player);
                UUID actor = player == null ? QqService.CONSOLE_OWNER : player;
                complete(sender, runtime.qq().groupCode(actor, args.length == 3 ? args[2] : null, () -> isAdmin(player)),
                    code -> "请在目标群由群主或管理员发送：@机器人 /绑定群 " + code);
                break;
            case "test":
                requireAdmin(player);
                if (args.length != 3) throw new WrongUsageException("/gtmon qq test <群目标或游戏 UUID>");
                complete(sender, runtime.qq().test(args[2], () -> isAdmin(player), player, player == null ? null : sender.getCommandSenderName()), value -> "测试投递结果：" + value.state);
                break;
            default: throw new WrongUsageException("/gtmon qq <bind|status|unbind|group-code|test>");
        }
    }

    private void config(ICommandSender sender, UUID player, String[] args) {
        if (args.length < 3) throw new WrongUsageException("/gtmon config <get|set> <参数> [值]");
        switch (args[1]) {
            case "get":
                if (args.length != 3 || runtime.config() == null) throw new IllegalArgumentException("配置尚未就绪或参数无效");
                String[] keys = args[2].split("\\.", -1);
                if (keys.length != 2) throw new IllegalArgumentException("使用配置组.字段名");
                JsonElement group = runtime.config().settingsView().get(keys[0]);
                JsonElement value = group == null || !group.isJsonObject() ? null : group.getAsJsonObject().get(keys[1]);
                reply(sender, value == null ? "未知或不公开的配置项" : value.toString());
                break;
            case "set":
                if (args.length < 4) throw new WrongUsageException("/gtmon config set <参数> <值>");
                String data = String.join(" ", Arrays.copyOfRange(args, 3, args.length));
                if (data.length() > 1024) throw new IllegalArgumentException("配置值超过长度限制");
                JsonElement decoded;
                try {
                    decoded = new Gson().fromJson(data, JsonElement.class);
                } catch (JsonParseException ex) {
                    decoded = new JsonPrimitive(data);
                }
                complete(sender, runtime.setting(args[2], decoded, player, () -> isAdmin(player)), Function.identity());
                break;
            default: throw new WrongUsageException("/gtmon config <get|set> <参数> [值]");
        }
    }

    private void manageAdmins(ICommandSender sender, String[] args) {
        DashboardAuth auth = runtime.auth();
        if (auth == null) throw new IllegalArgumentException("身份模块尚未就绪");
        if (args.length == 2 && "list".equals(args[1])) {
            reply(sender, "监控管理员：" + auth.admins());
            return;
        }
        if (args.length != 3 || !("grant".equals(args[1]) || "revoke".equals(args[1]))) {
            throw new WrongUsageException("/gtmon admin <grant|revoke|list> [UUID]");
        }
        UUID target = UUID.fromString(args[2]);
        complete(sender, runtime.write(sql -> auth.setAdmin(sql, target, "grant".equals(args[1]))),
            changed -> changed ? "已更新管理员授权" : "管理员授权无需修改");
    }

    private boolean isAdmin(UUID player) {
        DashboardAuth auth = runtime.auth();
        return player == null || auth != null && auth.isAdmin(player);
    }

    private void requireAdmin(UUID player) {
        if (!isAdmin(player)) throw new IllegalArgumentException("需要独立的监控管理员权限");
    }

    private static void requirePlayer(UUID player) {
        if (player == null) throw new IllegalArgumentException("请以已认证的游戏玩家身份操作");
    }

    private <T> void complete(ICommandSender sender, CompletableFuture<T> task, Function<T, String> message) {
        reply(sender, "任务已排队");
        task.whenComplete((result, error) -> replies.add(() -> {
            if (sender instanceof EntityPlayerMP && !server.getConfigurationManager().playerEntityList.contains(sender)) {
                return;
            }
            reply(sender, error == null ? message.apply(result) : "操作失败：" + error.getMessage());
        }));
    }

    void sendReplies() {
        for (int index = 0; index < 32; index++) {
            Runnable reply = replies.poll();
            if (reply == null) break;
            reply.run();
        }
    }

    private static void reply(ICommandSender sender, String message) {
        sender.addChatMessage(new ChatComponentText(message));
    }
}
