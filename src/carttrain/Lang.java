package carttrain;

import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

/** Texts in English and Portuguese: both travel together, and each player reads the one of their own game. */
final class Lang {
    private static final Pattern PAIR = Pattern.compile("\u0001([^\u0002]*)\u0002([^\u0003]*)\u0003");

    private Lang() {}

    static String both(String english, String portuguese) { return "\u0001" + english + "\u0002" + portuguese + "\u0003"; }

    static String in(CommandSender who, String text) {
        int group = who instanceof Player p && p.locale().getLanguage().equals("pt") ? 2 : 1;
        return PAIR.matcher(text).replaceAll(m -> Matcher.quoteReplacement(m.group(group)));
    }
}
