package tv.herrin.app.spiderdialog;

import java.net.URI;
import java.util.Locale;
import java.util.regex.Pattern;

/** Presents an instruction without interpreting or modifying the provider's authorization data. */
public final class AuthorizationPrompt {
    private static final Pattern ASIDE = Pattern.compile("\\([^()\\r\\n]*\\)|（[^（）\\r\\n]*）");
    private static final Pattern PRIVATE = Pattern.compile("(?i)://|\\b(?:dns|doh|token|cookie|ticket|authorization|secret|password|bearer)\\b|[?&=]");
    private static final Pattern ACTION = Pattern.compile("扫码|扫描|登录|授权|验证码|访问码|提取码|密码|确认|继续|(?i:\\bscan\\b|\\bsign in\\b|\\blog in\\b|\\bverification code\\b)");

    private static final Pattern SCAN = Pattern.compile("扫码|扫描|(?i:\\bscan\\b)");

    private AuthorizationPrompt() {}

    public static String instruction(String qr, String original) {
        return instruction(qr, original, false);
    }

    public static String instruction(String qr, String original, boolean hasImage) {
        boolean scanning = qr != null && !qr.isBlank() || hasImage && original != null && SCAN.matcher(original).find();
        String provider = provider(qr);
        if (provider != null) return "请使用" + provider + "扫码授权";
        if (original != null) {
            String text = original;
            for (int depth = 0; depth < 8 && ASIDE.matcher(text).find(); depth++)
                text = ASIDE.matcher(text).replaceAll("");
            if (scanning) {
                String matched = null;
                for (String name : new String[] {"百度网盘", "夸克网盘", "阿里云盘", "115网盘", "UC浏览器"}) {
                    if (!text.contains(name)) continue;
                    if (matched != null) { matched = null; break; }
                    matched = name;
                }
                if (matched != null) return "请使用" + matched + "扫码授权";
                // Some unknown providers require their own app, even though
                // the host cannot identify which one. Keep that operation.
                if (text.contains("来源应用") && SCAN.matcher(text).find()) return "请打开来源应用扫码。";
                return "请扫描二维码授权";
            }
            for (String clause : text.split("[\\r\\n。；;，,]+")) {
                String clean = clause.replaceAll("[\\p{Cc}\\p{Cf}]", "").trim();
                if (clean.length() <= 96 && ACTION.matcher(clean).find() && !PRIVATE.matcher(clean).find()
                        && clean.chars().noneMatch(ch -> ch == '(' || ch == ')' || ch == '（' || ch == '）'))
                    return clean + "。";
            }
        }
        return scanning ? "请扫描二维码授权" : "";
    }

    private static String provider(String qr) {
        if (qr == null || qr.length() > 4096) return null;
        try {
            URI uri = URI.create(qr);
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getRawUserInfo() != null || uri.getHost() == null)
                return null;
            return switch (uri.getHost().toLowerCase(Locale.ROOT)) {
                case "quark.cn", "pan.quark.cn", "su.quark.cn" -> "夸克网盘";
                case "pan.baidu.com", "passport.baidu.com" -> "百度网盘";
                case "uc.cn", "drive.uc.cn", "fast.uc.cn", "api.open.uc.cn" -> "UC浏览器";
                case "aliyundrive.com", "www.aliyundrive.com", "alipan.com", "www.alipan.com", "auth.alipan.com" -> "阿里云盘";
                case "115.com", "passport.115.com", "qrcodeapi.115.com" -> "115网盘";
                default -> null;
            };
        } catch (IllegalArgumentException invalidQr) {
            return null;
        }
    }
}
