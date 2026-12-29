package com.tvguo.castlist.mobile;

import android.graphics.Color;

import org.json.JSONObject;

import java.util.regex.Pattern;

/**
 * TV 端外观主题的只读镜像（方案 A：TV 是唯一权威，手机端不提供设置界面）。
 *
 * 手机端只在启动 / 下拉刷新时由 loadData() 查询一次 GET /api/theme，
 * 把 CSS 变量映射到原生控件颜色；TV 为旧版本（无该接口）、vars 为空对象、
 * 字段缺失或值非法时，一律回退到默认墨绿青，不阻塞列表加载。
 *
 * 默认值与 TV 端 assets/ui/panel.js 的 DEFAULT_VARS 保持一致；
 * 若以后改 TV 默认配色，请同步这里。
 */
public final class Theme {

    private static final String DEF_ACCENT      = "#075f5e";
    private static final String DEF_ACCENT_INK  = "#ffffff";
    private static final String DEF_BRAND_LIGHT = "#c4e8df";
    private static final String DEF_INK         = "#142b31";
    private static final String DEF_MUTED       = "#5d757a";

    /** 主色：选中页签背景、按钮文字、下拉刷新提示 */
    public final int accent;
    /** 主色上的文字色（TV derive() 会按主色亮度自动选黑/白，保证对比度） */
    public final int accentInk;
    /** 浅品牌色：未选中页签背景 */
    public final int brandLight;
    /** 正文深色 */
    public final int ink;
    /** 次要文字 */
    public final int muted;

    public Theme() {
        this(null);
    }

    private Theme(JSONObject vars) {
        accent     = pick(vars, "--accent",      DEF_ACCENT);
        accentInk  = pick(vars, "--accent-ink",  DEF_ACCENT_INK);
        brandLight = pick(vars, "--brand-light", DEF_BRAND_LIGHT);
        ink        = pick(vars, "--ink",         DEF_INK);
        muted      = pick(vars, "--muted",       DEF_MUTED);
    }

    /** 解析 /api/theme 返回的 vars；null / 空对象 / 非法值逐项回退默认 */
    public static Theme from(JSONObject vars) {
        return new Theme(vars);
    }

    /** build 147 (OPT-02): 5 个颜色字段完全相等——手机端 applyTheme 据此跳过无谓的三列表全量重绘。 */
    public boolean sameAs(Theme o) {
        return o != null && accent == o.accent && accentInk == o.accentInk
                && brandLight == o.brandLight && ink == o.ink && muted == o.muted;
    }

    /** build 147 (OPT-06): 颜色白名单正则预编译——原先每个字段 pick() 都 matches() 重编一次。 */
    private static final Pattern HEX_COLOR_PATTERN = Pattern.compile("#[0-9a-fA-F]{6}");

    private static int pick(JSONObject o, String key, String fallback) {
        String v = (o == null) ? null : o.optString(key, null);
        if (v == null || !HEX_COLOR_PATTERN.matcher(v).matches()) v = fallback;
        try {
            return Color.parseColor(v);
        } catch (Exception e) {
            return Color.parseColor(fallback);
        }
    }
}
