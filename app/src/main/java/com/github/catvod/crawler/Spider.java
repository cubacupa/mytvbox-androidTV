package com.github.catvod.crawler;

import android.content.Context;

import java.io.ByteArrayInputStream;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * catvod Spider ABI 宿主基类（精简版）。
 *
 * spider.jar 里的所有 csp_Xxx 类 extends 本类，且只用到：
 *   - 无参构造 <init>()
 *   - init(Context, String)（子类 invoke-super 调用）
 *   - 下面这些可被 override 的虚方法（宿主反射调用）
 * 不提供 net/js/local/dialog 等字段——经 dexdump 全量核对，jar 内子类未访问。
 * 方法签名必须与 catvod-api 一致，否则 dex 链接失败。
 */
public abstract class Spider implements AutoCloseable {

    public String siteKey;

    public Spider() {
    }

    public void init(Context context) throws Exception {
    }

    public void init(Context context, String extend) throws Exception {
        init(context);
    }

    public String homeContent(boolean filter) throws Exception {
        return "{\"class\":[]}";
    }

    public String homeVideoContent() throws Exception {
        return "{\"list\":[]}";
    }

    public String categoryContent(String tid, String pg, boolean filter, HashMap<String, String> extend) throws Exception {
        return "{\"list\":[]}";
    }

    public String detailContent(List<String> ids) throws Exception {
        return "{\"list\":[]}";
    }

    public String searchContent(String key, boolean quick) throws Exception {
        return searchContent(key, quick, "1");
    }

    public String searchContent(String key, boolean quick, String pg) throws Exception {
        return "{\"list\":[]}";
    }

    public String playerContent(String flag, String id, List<String> vipFlags) throws Exception {
        return "{}";
    }

    public String liveContent(String url) throws Exception {
        return "";
    }

    public boolean manualVideoCheck() throws Exception {
        return false;
    }

    public boolean isVideoFormat(String url) throws Exception {
        return false;
    }

    public Object[] proxy(Map<String, String> params) throws Exception {
        return new Object[]{404, "text/plain", new ByteArrayInputStream(new byte[0])};
    }

    public String action(String action) throws Exception {
        return "{}";
    }

    public void destroy() {
    }

    @Override
    public void close() {
    }
}
