/**
 * The online integration's core: everything the mod needs to talk to the World Autofish backend
 * (docs/PROTOCOL.md) and to keep its earnings statistics, without touching the game.
 *
 * <p>No class here uses Minecraft, Mojang or Fabric classes: only the JDK and Gson. That is what
 * lets {@code CloudTests} run outside the game. The game side (ticks, chat hooks, the HUD, the
 * settings screen, the framebuffer) lives in the parent package and calls in here.
 *
 * <p>The parts:
 * <ul>
 * <li>{@link io.github.worldautofish.cloud.Amounts}: reads "$15.84M", writes numbers for the HUD.</li>
 * <li>{@link io.github.worldautofish.cloud.ScoreboardLines}: finds the money and token lines of the sidebar.</li>
 * <li>{@link io.github.worldautofish.cloud.ChatLines}: recognises the server's own chat messages.</li>
 * <li>{@link io.github.worldautofish.cloud.ProfitTracker}: cumulative earnings and the session record, saved to a file.</li>
 * <li>{@link io.github.worldautofish.cloud.EventBuffer}: the file-backed queue of events the backend has not acknowledged.</li>
 * <li>{@link io.github.worldautofish.cloud.CloudConfig} and {@link io.github.worldautofish.cloud.CloudSettings}:
 * the config file with the device token, and the settings the backend sends.</li>
 * <li>{@link io.github.worldautofish.cloud.CloudLink}: pairing, the WebSocket, state, events, commands, screenshot uploads.</li>
 * <li>{@link io.github.worldautofish.cloud.ScreenshotEncoder}, {@link io.github.worldautofish.cloud.RateLimiter},
 * {@link io.github.worldautofish.cloud.RemoteCommand}, {@link io.github.worldautofish.cloud.CloudLog}: helpers.</li>
 * </ul>
 *
 * <p>Wiring, once, while the mod starts (these calls read small files):
 * <pre>{@code
 * CloudConfig config = CloudConfig.load(configDir.resolve(CloudConfig.FILE_NAME));
 * EventBuffer buffer = EventBuffer.open(configDir.resolve(EventBuffer.FILE_NAME));
 * ProfitTracker tracker = ProfitTracker.open(configDir.resolve(ProfitTracker.FILE_NAME), System.currentTimeMillis());
 * CloudLink link = new CloudLink(config, buffer, modVersion, tracker.trackerId());
 * tracker.setWriter(link.diskExecutor());
 * tracker.setListener(listener);   // turns samples, sessions and activity into link.event(...)
 * link.start();
 * }</pre>
 *
 * <p>Threads: the game thread calls the tracker and the link's quick methods; the link does all
 * network and disk work on its own daemon threads. When the game closes: {@code tracker.flush(now)}
 * and {@code link.close(2000)}.
 */
package io.github.worldautofish.cloud;
