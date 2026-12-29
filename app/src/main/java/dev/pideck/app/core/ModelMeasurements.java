package dev.pideck.app.core;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Date;
import java.text.DateFormat;

/** The last settled generation on this device, never the live character estimate or a catalog score. */
public final class ModelMeasurements {
    private static final String STORE = "pideck_model_measurements_v1";

    private ModelMeasurements() {}

    public record Sample(GenerationSpeed speed, long measuredAt) {
        public String summary(UiLanguage language) {
            return language.pick("Последний ответ · ", "Last answer · ")
                    + speed.label(language.locale, language);
        }

        public String details(UiLanguage language) {
            String time = DateFormat.getDateTimeInstance(
                    DateFormat.SHORT, DateFormat.SHORT, language.locale).format(new Date(measuredAt));
            return summary(language) + "\n" + time
                    + language.pick(" · Pi на этом телефоне. Скорость генерации зависит от запроса и нагрева.",
                            " · Pi on this phone. Generation speed varies with the prompt and temperature.");
        }
    }

    // A change of window must never inherit a sample measured at a different size.
    static String key(ModelSpec model) {
        return model.id + "/" + model.recommendedContext;
    }

    static String encode(ModelSpec model, GenerationSpeed speed, long time) {
        if (speed == null || speed.estimated || time <= 0) return null;
        return model.sha256 + "|" + speed.tokensPerSecond + "|" + speed.outputTokens + "|" + time;
    }

    static Sample decode(ModelSpec model, String encoded) {
        if (encoded == null || encoded.length() > 160) return null;
        String[] fields = encoded.split("\\|", -1);
        if (fields.length != 4 || !model.sha256.equals(fields[0])) return null;
        try {
            GenerationSpeed speed = GenerationSpeed.exact(
                    Double.parseDouble(fields[1]), Long.parseLong(fields[2]));
            long time = Long.parseLong(fields[3]);
            return speed == null || time <= 0 ? null : new Sample(speed, time);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public static void record(Context context, ModelSpec model, GenerationSpeed speed) {
        String encoded = encode(model, speed, System.currentTimeMillis());
        if (encoded != null) {
            context.getSharedPreferences(STORE, Context.MODE_PRIVATE).edit()
                    .putString(key(model), encoded).apply();
        }
    }

    public static Sample last(Context context, ModelSpec model) {
        SharedPreferences prefs = context.getSharedPreferences(STORE, Context.MODE_PRIVATE);
        try {
            return decode(model, prefs.getString(key(model), null));
        } catch (ClassCastException badPreference) {
            return null;
        }
    }
}
