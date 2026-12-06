package ru.mehanik88.efir;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class ChannelQuality {
    private static final String MARKER = "full[ ._-]*hd|ultra[ ._-]*hd|fhd|uhd|qhd|8k|4k|2k|hd|sd"
            + "|(?:4320|2160|1440|1080|720|576|540|480|360)[pi]";
    private static final Pattern SUFFIX = Pattern.compile("(?i)[\\s._|/–—-]+(" + MARKER + ")$");
    private static final Pattern BRACKET_SUFFIX = Pattern.compile("(?i)\\s*[\\[(](" + MARKER + ")[\\])]$");
    private static final Pattern BRACKET_PREFIX = Pattern.compile("(?i)^[\\[(](" + MARKER + ")[\\])]\\s+");
    private static final Pattern SIZE = Pattern.compile("(?i)^[0-9]{2,5}\\s*[xх×]\\s*([0-9]{3,4})$");
    private static final Pattern COUNTRY = Pattern.compile("(?i)(\\.[a-z]{2}(?:@[^.]+)?)$");

    final String name;
    final int height;

    private ChannelQuality(String name, int height) {
        this.name = name;
        this.height = height;
    }

    static ChannelQuality read(String title, String tvName, Map<String, String> attributes) {
        ChannelQuality shown = fromLabel(title);
        int height = resolution(attributes.getOrDefault("resolution", ""));
        if (height == 0) height = resolution(attributes.getOrDefault("tvg-quality", attributes.getOrDefault("quality", "")));
        if (height == 0) height = shown.height;
        if (height == 0) height = fromLabel(tvName).height;
        return new ChannelQuality(shown.name, height);
    }

    private static ChannelQuality fromLabel(String raw) {
        String title = Playlist.searchKey(raw).replaceAll("\\s+", " ");
        Matcher suffix = BRACKET_SUFFIX.matcher(title);
        boolean hasSuffix = suffix.find();
        if (!hasSuffix) {
            suffix = SUFFIX.matcher(title);
            hasSuffix = suffix.find();
        }
        if (hasSuffix && suffix.start() > 0) {
            return new ChannelQuality(title.substring(0, suffix.start()).trim(), resolution(suffix.group(1)));
        }
        Matcher prefix = BRACKET_PREFIX.matcher(title);
        if (prefix.find() && prefix.end() < title.length()) {
            return new ChannelQuality(title.substring(prefix.end()), resolution(prefix.group(1)));
        }
        return new ChannelQuality(title, 0);
    }

    private static int resolution(String value) {
        String quality = Playlist.searchKey(value);
        Matcher size = SIZE.matcher(quality);
        if (size.matches()) return Integer.parseInt(size.group(1));
        String tag = quality.replaceAll("[ ._-]+", "");
        switch (tag) {
            case "8k": return 4320;
            case "4k":
            case "uhd":
            case "ultrahd": return 2160;
            case "2k":
            case "qhd": return 1440;
            case "fhd":
            case "fullhd": return 1080;
            case "hd": return 720;
            case "sd": return 576;
            default:
                return tag.matches("(?:4320|2160|1440|1080|720|576|540|480|360)[pi]?")
                        ? Integer.parseInt(tag.replaceFirst("[pi]$", "")) : 0;
        }
    }

    static void hideLowerQuality(List<Playlist.Entry> channels, Map<String, Playlist.Entry> replacements) {
        Map<String, Playlist.Entry> byGroup = new HashMap<>();
        Map<String, Playlist.Entry> byId = new HashMap<>();
        for (Playlist.Entry channel : channels) {
            if (channel.quality.height == 0 || channel.quality.name.equals("без названия")) continue;
            byGroup.merge(groupKey(channel), channel, ChannelQuality::better);
            if (!channel.id.isEmpty()) byId.merge(idKey(channel), channel, ChannelQuality::better);
        }
        Map<Playlist.Entry, Playlist.Entry> lower = new HashMap<>();
        for (Playlist.Entry channel : channels) {
            Playlist.Entry group = byGroup.get(groupKey(channel));
            Playlist.Entry sameId = channel.id.isEmpty() ? null : byId.get(idKey(channel));
            Playlist.Entry best = group == null ? sameId : sameId == null ? group : better(group, sameId);
            // Providers commonly leave the SD version unmarked. Equal or unknown quality alone is not a duplicate.
            if (best != null && best.quality.height > (channel.quality.height == 0 ? 576 : channel.quality.height)) {
                lower.put(channel, best);
            }
        }
        if (lower.isEmpty()) return;
        for (Playlist.Entry channel : channels) {
            Playlist.Entry best = lower.get(channel);
            if (best == null) continue;
            while (lower.containsKey(best)) best = lower.get(best);
            if (best.lowerQuality.isEmpty()) best.lowerQuality = new ArrayList<>();
            best.lowerQuality.add(channel);
            replacements.put(channel.channelKey(), best);
        }
        channels.removeAll(lower.keySet());
        for (Playlist.Entry channel : channels) {
            if (channel.lowerQuality.isEmpty()) continue;
            channel.lowerQuality.sort(Comparator.comparingInt((Playlist.Entry entry) -> entry.quality.height).reversed());
            channel.lowerQuality = Collections.unmodifiableList(channel.lowerQuality);
        }
    }

    private static Playlist.Entry better(Playlist.Entry first, Playlist.Entry second) {
        return first.quality.height >= second.quality.height ? first : second;
    }

    private static String groupKey(Playlist.Entry channel) {
        return channel.quality.name + "\\n" + Playlist.searchKey(channel.group);
    }

    private static String idKey(Playlist.Entry channel) {
        String id = Playlist.searchKey(channel.id);
        Matcher country = COUNTRY.matcher(id);
        if (country.find()) id = fromLabel(id.substring(0, country.start())).name + country.group();
        else id = fromLabel(id).name;
        return channel.quality.name + "\\n" + id;
    }
}
