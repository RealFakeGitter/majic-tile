package com.buddyapps.majictile;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;

/** Small line icons drawn on the phone, one per tracker type: key, card, badge, wallet, phone, tile. */
final class Icons {

    static final int KEYS = 0;
    static final int CARD = 1;
    static final int BADGE = 2;
    static final int WALLET = 3;
    static final int PHONE = 4;
    static final int TILE = 5;

    static int kindOf(String archetype, String name) {
        String a = archetype == null ? "" : archetype.toUpperCase();
        String n = name == null ? "" : name.toLowerCase();
        if (a.contains("KEY") || n.contains("key") && !n.contains("card")) return KEYS;
        if (n.contains("wallet")) return WALLET;
        if (n.contains("card")) return CARD;
        if (a.contains("BADGE") || n.contains("badge") || n.contains("id")) return BADGE;
        if (a.contains("PHONE") || n.contains("phone") || n.contains("pixel") || n.contains("rog")) return PHONE;
        return TILE;
    }

    static int colorOf(int kind) {
        switch (kind) {
            case KEYS:
                return 0xFFFFC66B;
            case CARD:
                return 0xFF6BC4FF;
            case BADGE:
                return 0xFFC39BFF;
            case WALLET:
                return 0xFF7FE0A8;
            case PHONE:
                return 0xFF9AA7B8;
            default:
                return 0xFF4AF0C0;
        }
    }

    static Bitmap create(int kind, int sizePx, int color) {
        Bitmap bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        float s = sizePx;
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(color);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(s * 0.072f);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeJoin(Paint.Join.ROUND);

        switch (kind) {
            case KEYS:
                c.drawCircle(s * 0.31f, s * 0.5f, s * 0.145f, p);
                c.drawLine(s * 0.455f, s * 0.5f, s * 0.80f, s * 0.5f, p);
                c.drawLine(s * 0.65f, s * 0.5f, s * 0.65f, s * 0.66f, p);
                c.drawLine(s * 0.755f, s * 0.5f, s * 0.755f, s * 0.62f, p);
                break;
            case CARD: {
                RectF r = new RectF(s * 0.18f, s * 0.30f, s * 0.82f, s * 0.70f);
                c.drawRoundRect(r, s * 0.07f, s * 0.07f, p);
                c.drawLine(s * 0.18f, s * 0.44f, s * 0.82f, s * 0.44f, p);
                Paint fill = new Paint(p);
                fill.setStyle(Paint.Style.FILL);
                c.drawRect(s * 0.28f, s * 0.54f, s * 0.46f, s * 0.61f, fill);
                break;
            }
            case BADGE: {
                RectF r = new RectF(s * 0.26f, s * 0.26f, s * 0.74f, s * 0.80f);
                c.drawRoundRect(r, s * 0.07f, s * 0.07f, p);
                c.drawLine(s * 0.42f, s * 0.26f, s * 0.42f, s * 0.19f, p);
                c.drawLine(s * 0.58f, s * 0.26f, s * 0.58f, s * 0.19f, p);
                c.drawLine(s * 0.42f, s * 0.19f, s * 0.58f, s * 0.19f, p);
                c.drawCircle(s * 0.50f, s * 0.46f, s * 0.085f, p);
                c.drawLine(s * 0.36f, s * 0.62f, s * 0.64f, s * 0.62f, p);
                c.drawLine(s * 0.40f, s * 0.70f, s * 0.60f, s * 0.70f, p);
                break;
            }
            case WALLET: {
                RectF r = new RectF(s * 0.18f, s * 0.32f, s * 0.82f, s * 0.72f);
                c.drawRoundRect(r, s * 0.09f, s * 0.09f, p);
                c.drawLine(s * 0.62f, s * 0.32f, s * 0.62f, s * 0.72f, p);
                Paint fill = new Paint(p);
                fill.setStyle(Paint.Style.FILL);
                c.drawCircle(s * 0.72f, s * 0.52f, s * 0.035f, fill);
                break;
            }
            case PHONE: {
                RectF r = new RectF(s * 0.32f, s * 0.16f, s * 0.68f, s * 0.84f);
                c.drawRoundRect(r, s * 0.09f, s * 0.09f, p);
                c.drawLine(s * 0.45f, s * 0.75f, s * 0.55f, s * 0.75f, p);
                break;
            }
            default: {
                RectF r = new RectF(s * 0.23f, s * 0.23f, s * 0.77f, s * 0.77f);
                c.drawRoundRect(r, s * 0.13f, s * 0.13f, p);
                c.drawCircle(s * 0.5f, s * 0.5f, s * 0.085f, p);
                break;
            }
        }
        return bmp;
    }
}
