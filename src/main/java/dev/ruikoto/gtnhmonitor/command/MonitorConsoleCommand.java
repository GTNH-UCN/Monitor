package dev.ruikoto.gtnhmonitor.command;

import java.util.Collections;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import net.minecraft.command.CommandBase;
import net.minecraft.command.ICommandSender;
import net.minecraft.command.WrongUsageException;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.ChatComponentText;

/** 启动阶段的控制台诊断命令。 */
public final class MonitorConsoleCommand extends CommandBase {

    private final MinecraftServer server;
    private final Supplier<String> status;
    private final BooleanSupplier reload;

    public MonitorConsoleCommand(MinecraftServer server, Supplier<String> status, BooleanSupplier reload) {
        this.server = server;
        this.status = status;
        this.reload = reload;
    }

    @Override
    public String getCommandName() {
        return "gtnhmonitor";
    }

    @Override
    public List<String> getCommandAliases() {
        return Collections.singletonList("gtmon");
    }

    @Override
    public String getCommandUsage(ICommandSender sender) {
        return "/gtmon <status|reload>";
    }

    @Override
    public boolean canCommandSenderUseCommand(ICommandSender sender) {
        return sender == server;
    }

    @Override
    public void processCommand(ICommandSender sender, String[] args) {
        if (!canCommandSenderUseCommand(sender)) return;
        if (args.length != 1) throw new WrongUsageException(getCommandUsage(sender));
        switch (args[0]) {
            case "status":
                sender.addChatMessage(new ChatComponentText(status.get()));
                break;
            case "reload":
                sender.addChatMessage(new ChatComponentText(
                    reload.getAsBoolean() ? "重载请求已排队，结果见控制台日志" : "监控后台繁忙或正在停止"));
                break;
            default:
                throw new WrongUsageException(getCommandUsage(sender));
        }
    }
}
