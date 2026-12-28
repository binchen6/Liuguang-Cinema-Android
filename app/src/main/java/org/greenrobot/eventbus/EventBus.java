package org.greenrobot.eventbus;

/** Minimal no-op EventBus shim preventing NoClassDefFoundError in legacy spiders. */
public class EventBus {
    private static final EventBus DEFAULT = new EventBus();
    public static EventBus getDefault() { return DEFAULT; }
    public void register(Object subscriber) {}
    public void unregister(Object subscriber) {}
    public boolean isRegistered(Object subscriber) { return false; }
    public void post(Object event) {}
    public void postSticky(Object event) {}
    public void cancelEventDelivery(Object event) {}
}
