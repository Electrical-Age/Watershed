package org.erisia.watershed;

/**
 * Where the common mixins (Level's rain and thunder level) ask the client's weather, without naming client classes.
 * Set by client.ClientWeather; null on a dedicated server.
 */
public final class WeatherHooks {
    private WeatherHooks() {
    }

    public interface Client {
        /** Is the client being fed rain cells (else vanilla weather as is)? */
        boolean active();

        float rain(float partial);

        float thunder(float partial);
    }

    public static volatile Client client;
    /** Where the weather feed goes on the client. */
    public static volatile java.util.function.Consumer<Weather.Feed> feedSink = f -> {
    };
}
