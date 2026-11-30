package io.qvx7n.meter;

import android.content.Context;
import android.util.Log;

import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * JSON 持久化，文件结构与 PC 版 meter-monitor/data/ 完全一致：
 *   readings.json    { lastRefreshAt, series: { power: [...], water: [...] } }
 *   settings.json    { autoEnabled }
 *   schedule.json    { workday: [分钟数]|null, offday: ... }（两天型都默认时删除本文件）
 *   recharges.json   { records: { "key|ts": {...} } }
 *
 * 一致性约定：
 *   · 写文件走 tmp + rename，避免写一半被杀留下坏档
 *   · 读文件容忍 UTF-8 BOM（PC 记事本导出的文件会带，不处理会被静默当成没有配置）
 *   · 「schedule.json 存在 = 有手工覆盖」这个不变式由 deleteIfDefault 维持
 */
public final class Store {

    private static final String TAG = "QVX7N";

    private final File dir;

    public Store(Context app) {
        dir = new File(app.getFilesDir(), "data");
        if (!dir.exists()) {
            dir.mkdirs();
        }
    }

    // ------------------------------------------------------------------ 读写原语

    /** 读文本，容忍 BOM；文件不存在返回 null */
    public String readText(String name) {
        File f = new File(dir, name);
        if (!f.exists()) {
            return null;
        }
        try {
            byte[] raw = Files.readAllBytes(f.toPath());
            String s = new String(raw, StandardCharsets.UTF_8);
            if (s.length() > 0 && s.charAt(0) == '﻿') {
                s = s.substring(1);
            }
            return s;
        } catch (Exception e) {
            Log.w(TAG, "读取 " + name + " 失败: " + e.getMessage());
            return null;
        }
    }

    /** tmp + rename 原子写入 */
    public void writeText(String name, String content) {
        try {
            File tmp = new File(dir, name + ".tmp");
            Files.write(tmp.toPath(), content.getBytes(StandardCharsets.UTF_8));
            Path target = new File(dir, name).toPath();
            Files.move(tmp.toPath(), target, StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception e) {
            Log.e(TAG, "写入 " + name + " 失败: " + e.getMessage(), e);
        }
    }

    public JSONObject readJson(String name) {
        String t = readText(name);
        if (t == null || t.trim().isEmpty()) {
            return null;
        }
        try {
            return new JSONObject(t);
        } catch (Exception e) {
            Log.w(TAG, name + " 不是合法 JSON，按空处理");
            return null;
        }
    }

    public void writeJson(String name, JSONObject obj) {
        // toString(2) 在部分实现里会抛受检异常，用 toString() 兜底，避免为格式化把写入搞挂
        String text;
        try {
            text = obj.toString(2);
        } catch (Exception e) {
            text = obj.toString();
        }
        writeText(name, text.replace("\\/", "/"));
    }

    public void delete(String name) {
        File f = new File(dir, name);
        if (f.exists()) {
            f.delete();
        }
    }

    public boolean exists(String name) {
        return new File(dir, name).exists();
    }
}