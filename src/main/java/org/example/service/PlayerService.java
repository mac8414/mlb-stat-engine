package org.example.service;

import org.example.model.*;
import org.json.JSONArray;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.LocalDate;
import java.time.Year;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

@Service
public class PlayerService {

    private static final Logger log = LoggerFactory.getLogger(PlayerService.class);

    private final HttpClient client = HttpClient.newHttpClient();

    /** Player lookups fan out several independent MLB API calls; run them concurrently. */
    private final ExecutorService apiPool = Executors.newFixedThreadPool(8, r -> {
        Thread t = new Thread(r, "mlb-api");
        t.setDaemon(true);
        return t;
    });

    private <T> CompletableFuture<T> async(Supplier<T> task) {
        return CompletableFuture.supplyAsync(task, apiPool);
    }

    /** A career-best line: the stat value and the season it happened. */
    private record BestSeason(String value, String season) {}

    public PlayerStatsResponse getPlayerStats(String name, String year, String teamHint) {
        PlayerStatsResponse response = new PlayerStatsResponse();
        try {
            String searchUrl = "https://statsapi.mlb.com/api/v1/people/search?names="
                    + name.replace(" ", "+") + "&sportIds=1";
            JSONArray people = new JSONObject(get(searchUrl)).optJSONArray("people");

            if (people == null || people.isEmpty()) {
                response.error = "No players found for: " + name;
                return response;
            }

            JSONObject player;
            if (people.length() > 1 && (teamHint == null || teamHint.isBlank())) {
                // Multiple matches — return candidate list for disambiguation
                List<PlayerMatch> matches = new ArrayList<>();
                for (int i = 0; i < people.length(); i++) {
                    JSONObject p = people.getJSONObject(i);
                    PlayerMatch m = new PlayerMatch();
                    m.id = p.getInt("id");
                    m.fullName = p.getString("fullName");
                    m.team = getTeamForYear(m.id, year);
                    matches.add(m);
                }
                response.multipleMatches = matches;
                return response;
            } else if (people.length() > 1) {
                // Use teamHint to pick the right player
                JSONObject match = null;
                for (int i = 0; i < people.length(); i++) {
                    JSONObject p = people.getJSONObject(i);
                    String team = getTeamForYear(p.getInt("id"), year);
                    if (team.toLowerCase().contains(teamHint.toLowerCase())) {
                        match = p;
                        break;
                    }
                }
                player = match != null ? match : people.getJSONObject(0);
            } else {
                player = people.getJSONObject(0);
            }

            int id = player.getInt("id");
            response.playerId = id;
            response.fullName = player.getString("fullName");
            response.position = player.optJSONObject("primaryPosition") != null
                    ? player.getJSONObject("primaryPosition").getString("name") : "Unknown";
            response.season = year;

            int currentYear = Year.now().getValue();
            response.asOf = year.equals(String.valueOf(currentYear))
                    ? LocalDate.now().format(DateTimeFormatter.ofPattern("MMMM d, yyyy"))
                    : "End of season";

            String statsUrl = "https://statsapi.mlb.com/api/v1/people/" + id
                    + "/stats?stats=season&group=hitting,pitching&season=" + year;
            JSONArray statsArray = new JSONObject(get(statsUrl)).optJSONArray("stats");

            if (statsArray == null || statsArray.isEmpty()) {
                response.error = "No stats found for " + response.fullName + " in " + year + ".";
                return response;
            }

            for (int i = 0; i < statsArray.length(); i++) {
                JSONObject statGroup = statsArray.getJSONObject(i);
                String group = statGroup.getJSONObject("group").getString("displayName");
                JSONArray splits = statGroup.optJSONArray("splits");
                if (splits == null || splits.isEmpty()) continue;

                JSONObject stat = splits.getJSONObject(0).getJSONObject("stat");
                if (response.team == null && splits.getJSONObject(0).optJSONObject("team") != null) {
                    response.team = splits.getJSONObject(0).getJSONObject("team").getString("name");
                }

                if (group.equals("hitting")) {
                    HittingStats h = new HittingStats();
                    h.games = stat.optInt("gamesPlayed");
                    h.avg = stat.optString("avg", "---");
                    h.obp = stat.optString("obp", "---");
                    h.slg = stat.optString("slg", "---");
                    h.ops = stat.optString("ops", "---");
                    h.homeRuns = stat.optInt("homeRuns");
                    h.rbi = stat.optInt("rbi");
                    h.runs = stat.optInt("runs");
                    h.stolenBases = stat.optInt("stolenBases");
                    h.strikeOuts = stat.optInt("strikeOuts");
                    response.hitting = h;
                } else if (group.equals("pitching")) {
                    PitchingStats p = new PitchingStats();
                    p.games = stat.optInt("gamesPlayed");
                    p.wins = stat.optInt("wins");
                    p.losses = stat.optInt("losses");
                    p.era = stat.optString("era", "---");
                    p.whip = stat.optString("whip", "---");
                    p.inningsPitched = stat.optString("inningsPitched", "---");
                    p.strikeOuts = stat.optInt("strikeOuts");
                    p.walks = stat.optInt("baseOnBalls");
                    response.pitching = p;
                }
            }

            if (response.hitting == null && response.pitching == null) {
                response.error = "No stats found for " + response.fullName + " in " + year + ".";
            }

            // A player with both lines (a pitcher who took a few ABs) reads as a pitcher unless
            // he's a listed position player or two-way player.
            response.pitcherView = response.pitching != null
                    && (response.hitting == null || "Pitcher".equals(response.position));

            // The remaining lookups only need the player id and are independent of each other,
            // so fan them out rather than paying six round trips to the MLB API in series.
            if (response.hitting != null || response.pitching != null) {
                boolean isCurrentSeason = year.equals(String.valueOf(currentYear));
                String group = response.pitcherView ? "pitching" : "hitting";

                CompletableFuture<PlayerStatsResponse.Streak> streakF =
                        async(() -> computeStreak(id, group, year, isCurrentSeason));
                // Recent form is a current-season-only concept
                CompletableFuture<PlayerStatsResponse.SplitLine> l7F  = splitAsync(isCurrentSeason, id, group, year, 7);
                CompletableFuture<PlayerStatsResponse.SplitLine> l14F = splitAsync(isCurrentSeason, id, group, year, 14);
                CompletableFuture<PlayerStatsResponse.SplitLine> l30F = splitAsync(isCurrentSeason, id, group, year, 30);
                CompletableFuture<BestSeason> bestAvgF = async(() -> fetchCareerBestAvg(id));
                CompletableFuture<BestSeason> bestEraF = async(() -> fetchCareerBestEra(id));

                response.streak = streakF.join();

                PlayerStatsResponse.RecentForm form = new PlayerStatsResponse.RecentForm();
                form.l7  = l7F.join();
                form.l14 = l14F.join();
                form.l30 = l30F.join();
                if (form.l7 != null || form.l14 != null || form.l30 != null) {
                    response.recentForm = form;
                }

                BestSeason bestAvg = bestAvgF.join();
                if (bestAvg != null) {
                    response.careerBestAvg = bestAvg.value();
                    response.careerBestAvgYear = bestAvg.season();
                }
                BestSeason bestEra = bestEraF.join();
                if (bestEra != null) {
                    response.careerBestEra = bestEra.value();
                    response.careerBestEraYear = bestEra.season();
                }
            }
        } catch (Exception e) {
            response.error = "Error fetching stats: " + e.getMessage();
        }
        return response;
    }

    public LeadersResponse getLeaders(String startYearStr, String endYearStr, String statType) {
        LeadersResponse response = new LeadersResponse();
        try {
            int startYear = Integer.parseInt(startYearStr.trim());
            int endYear = Integer.parseInt(endYearStr.trim());
            if (endYear < startYear) endYear = startYear;

            boolean isEra   = statType.equalsIgnoreCase("ERA");
            boolean isEraRp = statType.equalsIgnoreCase("ERA_RP");
            boolean isPitching = isEra || isEraRp;
            response.statLabel = isPitching ? "ERA" : "AVG";
            response.title = isEra ? "ERA Leaders — Starters (Lowest)"
                    : isEraRp ? "ERA Leaders — Relievers (Lowest)"
                    : "Batting Average Leaders";
            response.yearRange = startYear == endYear ? String.valueOf(startYear) : startYear + "-" + endYear;

            List<double[]> values = new ArrayList<>();
            List<LeaderEntry> entries = new ArrayList<>();

            // MLB qualification thresholds:
            //   Batting: 3.1 PA/game = 502 PA over 162 games
            //   Starters ERA: 1 IP/game = 162 IP over 162 games
            //   Relievers ERA: 50–161 IP (meaningful sample, excludes starters)
            final int MIN_PA          = 502;
            final double MIN_IP_SP    = 162.0;
            final double MIN_IP_RP    = 50.0;
            final double MAX_IP_RP    = 161.2;

            for (int year = startYear; year <= endYear; year++) {
                if (isPitching) {
                    String url = "https://statsapi.mlb.com/api/v1/stats"
                            + "?stats=season&group=pitching&season=" + year
                            + "&sportIds=1&playerPool=all&limit=1000&sortStat=era&order=asc";
                    JSONObject json = new JSONObject(get(url));
                    JSONArray statsArr = json.optJSONArray("stats");
                    if (statsArr == null || statsArr.isEmpty()) continue;
                    JSONArray splits = statsArr.getJSONObject(0).optJSONArray("splits");
                    if (splits == null) continue;

                    for (int i = 0; i < splits.length(); i++) {
                        JSONObject split = splits.getJSONObject(i);
                        JSONObject stat = split.getJSONObject("stat");
                        String eraStr = stat.optString("era", "");
                        String ipStr  = stat.optString("inningsPitched", "0");
                        if (eraStr.isEmpty()) continue;
                        try {
                            double era = Double.parseDouble(eraStr);
                            double ip  = Double.parseDouble(ipStr.isEmpty() ? "0" : ipStr);
                            // Apply IP window based on starter vs reliever mode
                            if (isEra   && ip < MIN_IP_SP) continue;
                            if (isEraRp && (ip < MIN_IP_RP || ip > MAX_IP_RP)) continue;
                            String playerName = split.getJSONObject("player").getString("fullName");
                            String team = split.optJSONObject("team") != null
                                    ? split.getJSONObject("team").getString("name") : "---";
                            LeaderEntry entry = new LeaderEntry();
                            entry.playerName = playerName;
                            entry.team = team;
                            entry.value = eraStr;
                            entry.season = String.valueOf(year);
                            values.add(new double[]{era});
                            entries.add(entry);
                        } catch (NumberFormatException ignored) {}
                    }
                } else {
                    // Fetch all hitters via stats endpoint; apply 502 PA minimum (MLB standard qualifier).
                    String url = "https://statsapi.mlb.com/api/v1/stats"
                            + "?stats=season&group=hitting&season=" + year
                            + "&sportIds=1&playerPool=all&limit=1000&sortStat=avg&order=desc";
                    JSONObject json = new JSONObject(get(url));
                    JSONArray statsArr = json.optJSONArray("stats");
                    if (statsArr == null || statsArr.isEmpty()) continue;
                    JSONArray splits = statsArr.getJSONObject(0).optJSONArray("splits");
                    if (splits == null) continue;

                    for (int i = 0; i < splits.length(); i++) {
                        JSONObject split = splits.getJSONObject(i);
                        JSONObject stat = split.getJSONObject("stat");
                        String avgStr = stat.optString("avg", "");
                        int pa = stat.optInt("plateAppearances", 0);
                        if (avgStr.isEmpty() || pa < MIN_PA) continue;
                        try {
                            double avg = Double.parseDouble(avgStr);
                            String playerName = split.getJSONObject("player").getString("fullName");
                            String team = split.optJSONObject("team") != null
                                    ? split.getJSONObject("team").getString("name") : "---";
                            LeaderEntry entry = new LeaderEntry();
                            entry.playerName = playerName;
                            entry.team = team;
                            entry.value = avgStr;
                            entry.season = String.valueOf(year);
                            values.add(new double[]{avg});
                            entries.add(entry);
                        } catch (NumberFormatException ignored) {}
                    }
                }
            }

            if (entries.isEmpty()) {
                response.error = "No leaders found for " + response.yearRange + ".";
                return response;
            }

            List<Integer> indices = new ArrayList<>();
            for (int i = 0; i < entries.size(); i++) indices.add(i);
            indices.sort((a, b) -> isPitching
                    ? Double.compare(values.get(a)[0], values.get(b)[0])
                    : Double.compare(values.get(b)[0], values.get(a)[0]));

            List<LeaderEntry> top = new ArrayList<>();
            for (int i = 0; i < Math.min(5, indices.size()); i++) {
                LeaderEntry e = entries.get(indices.get(i));
                e.rank = i + 1;
                top.add(e);
            }
            response.leaders = top;

        } catch (NumberFormatException e) {
            response.error = "Invalid year format.";
        } catch (Exception e) {
            response.error = "Error fetching leaders: " + e.getMessage();
        }
        return response;
    }

    private String getTeamForYear(int playerId, String year) {
        try {
            String url = "https://statsapi.mlb.com/api/v1/people/" + playerId
                    + "/stats?stats=season&group=hitting,pitching&season=" + year;
            JSONArray stats = new JSONObject(get(url)).optJSONArray("stats");
            if (stats != null) {
                for (int i = 0; i < stats.length(); i++) {
                    JSONArray splits = stats.getJSONObject(i).optJSONArray("splits");
                    if (splits != null && !splits.isEmpty()) {
                        JSONObject team = splits.getJSONObject(0).optJSONObject("team");
                        if (team != null) return team.getString("name");
                    }
                }
            }
        } catch (Exception ignored) {}
        return "";
    }

    private String get(String url) throws Exception {
        log.debug("MLB API GET: {}", url);
        HttpRequest request = HttpRequest.newBuilder().uri(URI.create(url)).build();
        String body = client.send(request, HttpResponse.BodyHandlers.ofString()).body();
        log.debug("MLB API response length: {} chars", body.length());
        return body;
    }

    private CompletableFuture<PlayerStatsResponse.SplitLine> splitAsync(boolean enabled, int id,
                                                                        String group, String year, int games) {
        return enabled ? async(() -> fetchSplit(id, group, year, games))
                       : CompletableFuture.completedFuture(null);
    }

    /** Best qualifying batting average of a career (50+ AB, to keep cup-of-coffee seasons out). */
    private BestSeason fetchCareerBestAvg(int id) {
        try {
            String url = "https://statsapi.mlb.com/api/v1/people/" + id
                    + "/stats?stats=yearByYear&group=hitting&sportId=1";
            JSONArray careerStats = new JSONObject(get(url)).optJSONArray("stats");
            if (careerStats == null || careerStats.isEmpty()) return null;
            JSONArray splits = careerStats.getJSONObject(0).optJSONArray("splits");
            if (splits == null) return null;

            double bestAvg = -1;
            String bestYear = null;
            for (int i = 0; i < splits.length(); i++) {
                JSONObject split = splits.getJSONObject(i);
                String avgStr = split.getJSONObject("stat").optString("avg", "");
                int atBats = split.getJSONObject("stat").optInt("atBats", 0);
                if (avgStr.isEmpty() || atBats < 50) continue;
                try {
                    double avg = Double.parseDouble(avgStr);
                    if (avg > bestAvg) { bestAvg = avg; bestYear = split.optString("season", ""); }
                } catch (NumberFormatException ignored) {}
            }
            return bestYear != null ? new BestSeason(String.format("%.3f", bestAvg), bestYear) : null;
        } catch (Exception e) {
            log.debug("Could not fetch career best AVG for player {}: {}", id, e.getMessage());
            return null;
        }
    }

    /** Best qualifying ERA of a career (30+ IP, to avoid fluky small samples). */
    private BestSeason fetchCareerBestEra(int id) {
        try {
            String url = "https://statsapi.mlb.com/api/v1/people/" + id
                    + "/stats?stats=yearByYear&group=pitching&sportId=1";
            JSONArray careerPitching = new JSONObject(get(url)).optJSONArray("stats");
            if (careerPitching == null || careerPitching.isEmpty()) return null;
            JSONArray splits = careerPitching.getJSONObject(0).optJSONArray("splits");
            if (splits == null) return null;

            double bestEra = Double.MAX_VALUE;
            String bestYear = null;
            for (int i = 0; i < splits.length(); i++) {
                JSONObject split = splits.getJSONObject(i);
                JSONObject stat = split.getJSONObject("stat");
                String eraStr = stat.optString("era", "");
                String ipStr = stat.optString("inningsPitched", "0");
                if (eraStr.isEmpty()) continue;
                try {
                    if (Double.parseDouble(ipStr.isEmpty() ? "0" : ipStr) < 30) continue;
                    double era = Double.parseDouble(eraStr);
                    if (era < bestEra) { bestEra = era; bestYear = split.optString("season", ""); }
                } catch (NumberFormatException ignored) {}
            }
            return bestYear != null ? new BestSeason(String.format("%.2f", bestEra), bestYear) : null;
        } catch (Exception e) {
            log.debug("Could not fetch career best ERA for player {}: {}", id, e.getMessage());
            return null;
        }
    }

    private static final String[] MONTH_ABBREV =
            {"JAN","FEB","MAR","APR","MAY","JUN","JUL","AUG","SEP","OCT","NOV","DEC"};

    /** "2026-08-03" -> "AUG 3" */
    private String shortDate(String iso) {
        try {
            LocalDate d = LocalDate.parse(iso);
            return MONTH_ABBREV[d.getMonthValue() - 1] + " " + d.getDayOfMonth();
        } catch (Exception e) {
            return iso;
        }
    }

    /** Outs -> baseball innings notation (10 outs -> "3.1") */
    private String outsToIp(int outs) {
        return (outs / 3) + "." + (outs % 3);
    }

    /**
     * Current hitting / scoreless-outing streak from the season game log.
     * When {@code currentSeason} is false the season's longest streak is returned instead,
     * since an "active" streak is meaningless for a season already in the books.
     */
    private PlayerStatsResponse.Streak computeStreak(int playerId, String group,
                                                     String season, boolean currentSeason) {
        try {
            String url = "https://statsapi.mlb.com/api/v1/people/" + playerId
                    + "/stats?stats=gameLog&group=" + group + "&gameType=R&season=" + season;
            JSONArray statsArr = new JSONObject(get(url)).optJSONArray("stats");
            if (statsArr == null || statsArr.isEmpty()) return null;
            JSONArray splits = statsArr.getJSONObject(0).optJSONArray("splits");
            if (splits == null || splits.isEmpty()) return null;
            // MLB returns the game log oldest-first
            return group.equals("pitching")
                    ? pitchingStreak(splits, currentSeason)
                    : hittingStreak(splits, currentSeason);
        } catch (Exception e) {
            log.debug("Could not compute streak for player {} ({}): {}", playerId, group, e.getMessage());
            return null;
        }
    }

    /**
     * MLB rule 9.23(a): a hitting streak survives a game in which every plate appearance was a
     * walk, HBP, interference or sacrifice bunt — but a sacrifice fly with no hit ends it.
     * Such a game is neither counted nor treated as a break.
     */
    private boolean skipsStreak(JSONObject stat) {
        return stat.optInt("hits") == 0
                && stat.optInt("atBats") == 0
                && stat.optInt("sacFlies") == 0;
    }

    private PlayerStatsResponse.Streak hittingStreak(JSONArray splits, boolean currentSeason) {
        if (!currentSeason) {
            int best = 0, run = 0;
            String runStart = null, bestStart = null, bestEnd = null;
            for (int i = 0; i < splits.length(); i++) {
                JSONObject sp = splits.getJSONObject(i);
                JSONObject st = sp.getJSONObject("stat");
                if (skipsStreak(st)) continue;
                if (st.optInt("hits") > 0) {
                    if (run == 0) runStart = sp.optString("date", "");
                    run++;
                    if (run > best) { best = run; bestStart = runStart; bestEnd = sp.optString("date", ""); }
                } else {
                    run = 0;
                }
            }
            if (best < 2) return null;
            PlayerStatsResponse.Streak s = new PlayerStatsResponse.Streak();
            s.type = "HIT";
            s.games = best;
            s.current = false;
            s.label = best + "-GAME HIT STREAK";
            s.detail = "SEASON BEST &middot; " + shortDate(bestStart) + " – " + shortDate(bestEnd);
            return s;
        }

        // Active hit streak, walking back from the most recent game
        int games = 0, hits = 0, atBats = 0, homeRuns = 0;
        String since = null;
        for (int i = splits.length() - 1; i >= 0; i--) {
            JSONObject sp = splits.getJSONObject(i);
            JSONObject st = sp.getJSONObject("stat");
            if (skipsStreak(st)) continue;
            if (st.optInt("hits") == 0) break;
            games++;
            hits     += st.optInt("hits");
            atBats   += st.optInt("atBats");
            homeRuns += st.optInt("homeRuns");
            since = sp.optString("date", "");
        }
        if (games >= 2) {
            PlayerStatsResponse.Streak s = new PlayerStatsResponse.Streak();
            s.type = "HIT";
            s.games = games;
            s.current = true;
            s.label = games + "-GAME HIT STREAK";
            s.detail = hits + "-FOR-" + atBats
                    + (homeRuns > 0 ? " &middot; " + homeRuns + " HR" : "")
                    + (since != null && !since.isEmpty() ? " &middot; SINCE " + shortDate(since) : "");
            return s;
        }

        // No streak — is he in a slide instead?
        int cold = 0, coldAtBats = 0;
        for (int i = splits.length() - 1; i >= 0; i--) {
            JSONObject st = splits.getJSONObject(i).getJSONObject("stat");
            if (skipsStreak(st)) continue;
            if (st.optInt("hits") > 0) break;
            cold++;
            coldAtBats += st.optInt("atBats");
        }
        if (cold >= 2) {
            PlayerStatsResponse.Streak s = new PlayerStatsResponse.Streak();
            s.type = "HITLESS";
            s.games = cold;
            s.current = true;
            s.label = "0-FOR-" + coldAtBats;
            s.detail = cold + " GAMES SINCE LAST HIT";
            return s;
        }

        return lastGameStreak(splits, "LAST GAME");
    }

    private PlayerStatsResponse.Streak pitchingStreak(JSONArray splits, boolean currentSeason) {
        if (!currentSeason) {
            int best = 0, run = 0;
            String runStart = null, bestStart = null, bestEnd = null;
            for (int i = 0; i < splits.length(); i++) {
                JSONObject sp = splits.getJSONObject(i);
                if (sp.getJSONObject("stat").optInt("earnedRuns") == 0) {
                    if (run == 0) runStart = sp.optString("date", "");
                    run++;
                    if (run > best) { best = run; bestStart = runStart; bestEnd = sp.optString("date", ""); }
                } else {
                    run = 0;
                }
            }
            if (best < 2) return null;
            PlayerStatsResponse.Streak s = new PlayerStatsResponse.Streak();
            s.type = "SCORELESS";
            s.games = best;
            s.current = false;
            s.label = best + " SCORELESS OUTINGS";
            s.detail = "SEASON BEST &middot; " + shortDate(bestStart) + " – " + shortDate(bestEnd);
            return s;
        }

        int games = 0, outs = 0, strikeOuts = 0;
        String since = null;
        for (int i = splits.length() - 1; i >= 0; i--) {
            JSONObject sp = splits.getJSONObject(i);
            JSONObject st = sp.getJSONObject("stat");
            if (st.optInt("earnedRuns") != 0) break;
            games++;
            outs       += st.optInt("outs");
            strikeOuts += st.optInt("strikeOuts");
            since = sp.optString("date", "");
        }
        if (games >= 2) {
            PlayerStatsResponse.Streak s = new PlayerStatsResponse.Streak();
            s.type = "SCORELESS";
            s.games = games;
            s.current = true;
            s.label = games + " SCORELESS OUTINGS";
            s.detail = outsToIp(outs) + " IP &middot; " + strikeOuts + " K"
                    + (since != null && !since.isEmpty() ? " &middot; SINCE " + shortDate(since) : "");
            return s;
        }

        return lastGameStreak(splits, "LAST OUTING");
    }

    /** Fallback badge: no streak either way, so show the most recent game line. */
    private PlayerStatsResponse.Streak lastGameStreak(JSONArray splits, String label) {
        JSONObject last = splits.getJSONObject(splits.length() - 1);
        String summary = last.getJSONObject("stat").optString("summary", "");
        if (summary.isEmpty()) return null;
        PlayerStatsResponse.Streak s = new PlayerStatsResponse.Streak();
        s.type = "NONE";
        s.games = 0;
        s.current = true;
        s.label = label;
        s.detail = shortDate(last.optString("date", "")) + " &middot; " + summary.toUpperCase();
        return s;
    }

    private PlayerStatsResponse.SplitLine fetchSplit(int playerId, String group, String season, int games) {
        try {
            String url = "https://statsapi.mlb.com/api/v1/people/" + playerId
                    + "/stats?stats=lastXGames&group=" + group + "&gameType=R&season=" + season + "&limit=" + games;
            JSONArray statsArr = new JSONObject(get(url)).optJSONArray("stats");
            if (statsArr == null || statsArr.isEmpty()) return null;
            JSONArray splits = statsArr.getJSONObject(0).optJSONArray("splits");
            if (splits == null || splits.isEmpty()) return null;
            JSONObject s = splits.getJSONObject(0).getJSONObject("stat");
            PlayerStatsResponse.SplitLine line = new PlayerStatsResponse.SplitLine();
            line.games = s.optInt("gamesPlayed", games);
            if (group.equals("hitting")) {
                line.avg        = s.optString("avg", "---");
                line.ops        = s.optString("ops", "---");
                line.obp        = s.optString("obp", "---");
                line.slg        = s.optString("slg", "---");
                line.homeRuns   = s.optInt("homeRuns");
                line.rbi        = s.optInt("rbi");
                line.strikeOuts = s.optInt("strikeOuts");
            } else {
                line.era            = s.optString("era", "---");
                line.whip           = s.optString("whip", "---");
                line.inningsPitched = s.optString("inningsPitched", "---");
                line.wins           = s.optInt("wins");
                line.losses         = s.optInt("losses");
                line.strikeOuts     = s.optInt("strikeOuts");
            }
            return line;
        } catch (Exception e) {
            log.debug("Could not fetch split (L{}) for player {}: {}", games, playerId, e.getMessage());
            return null;
        }
    }

    /** Extract the best TV callsign from a game's broadcasts array. Prefers national English TV, falls back to home team local TV. */
    private String extractTvNetwork(JSONObject game) {
        JSONArray bcs = game.optJSONArray("broadcasts");
        if (bcs == null) return "";
        // Collect English TV broadcasts
        List<String> national = new ArrayList<>();
        List<String> local    = new ArrayList<>();
        for (int i = 0; i < bcs.length(); i++) {
            JSONObject b = bcs.optJSONObject(i);
            if (b == null) continue;
            if (!"TV".equals(b.optString("type"))) continue;
            if (!"en".equals(b.optString("language", "en"))) continue;
            String cs = b.optString("callSign", b.optString("name", "")).trim();
            if (cs.isEmpty()) continue;
            if (b.optBoolean("isNational")) national.add(cs);
            else local.add(cs);
        }
        if (!national.isEmpty()) return national.get(0);
        // Return home team's local TV if available
        for (int i = 0; i < bcs.length(); i++) {
            JSONObject b = bcs.optJSONObject(i);
            if (b == null) continue;
            if (!"TV".equals(b.optString("type"))) continue;
            if (!"en".equals(b.optString("language", "en"))) continue;
            if ("home".equals(b.optString("homeAway"))) {
                String cs = b.optString("callSign", b.optString("name", "")).trim();
                if (!cs.isEmpty()) return cs;
            }
        }
        return local.isEmpty() ? "" : local.get(0);
    }

    public List<ScoreboardGame> getScores(String division, String date) {
        List<ScoreboardGame> games = new ArrayList<>();
        try {
            // Map short division name to MLB API division name substring.
            // null means "no filter" — show every game on the slate.
            String divFilter = switch (division.toUpperCase().replace("-", " ").trim()) {
                case "ALL GAMES", "ALL" -> null;
                case "AL EAST"    -> "American League East";
                case "AL CENTRAL" -> "American League Central";
                case "AL WEST"    -> "American League West";
                case "NL EAST"    -> "National League East";
                case "NL CENTRAL" -> "National League Central";
                case "NL WEST"    -> "National League West";
                default           -> division;
            };

            String dateStr = (date != null && !date.isBlank()) ? date
                    : LocalDate.now(java.time.ZoneId.of("America/New_York")).toString();
            String url = "https://statsapi.mlb.com/api/v1/schedule?sportId=1&date=" + dateStr
                    + "&hydrate=linescore,team,broadcasts";
            JSONObject json = new JSONObject(get(url));
            JSONArray dates = json.optJSONArray("dates");
            if (dates == null || dates.isEmpty()) return games;

            JSONArray gameList = dates.getJSONObject(0).optJSONArray("games");
            if (gameList == null) return games;

            for (int i = 0; i < gameList.length(); i++) {
                JSONObject g = gameList.getJSONObject(i);
                JSONObject away = g.getJSONObject("teams").getJSONObject("away");
                JSONObject home = g.getJSONObject("teams").getJSONObject("home");
                JSONObject awayTeam = away.getJSONObject("team");
                JSONObject homeTeam = home.getJSONObject("team");

                String awayDiv = awayTeam.optJSONObject("division") != null
                        ? awayTeam.getJSONObject("division").optString("name", "") : "";
                String homeDiv = homeTeam.optJSONObject("division") != null
                        ? homeTeam.getJSONObject("division").optString("name", "") : "";

                if (divFilter != null && !awayDiv.equals(divFilter) && !homeDiv.equals(divFilter)) continue;

                ScoreboardGame sg = new ScoreboardGame();
                sg.gamePk     = g.optInt("gamePk", 0);
                sg.awayTeamId = awayTeam.optInt("id", 0);
                sg.homeTeamId = homeTeam.optInt("id", 0);
                sg.awayAbbrev = awayTeam.optString("abbreviation", awayTeam.getString("name"));
                sg.homeAbbrev = homeTeam.optString("abbreviation", homeTeam.getString("name"));
                sg.awayName   = awayTeam.getString("name");
                sg.homeName   = homeTeam.getString("name");
                sg.awayScore  = away.optInt("score", 0);
                sg.homeScore  = home.optInt("score", 0);

                String state = g.getJSONObject("status").getString("detailedState");
                sg.isFinal = state.equals("Final") || state.equals("Game Over");
                sg.isLive  = state.equals("In Progress") || state.contains("Warmup") || state.contains("Delayed");
                sg.status  = sg.isFinal ? "FINAL" : sg.isLive ? "LIVE" : state.toUpperCase();

                JSONObject ls = g.optJSONObject("linescore");
                sg.awayInnings = new ArrayList<>();
                sg.homeInnings = new ArrayList<>();

                if (ls != null) {
                    JSONArray innings = ls.optJSONArray("innings");
                    if (innings != null) {
                        for (int j = 0; j < innings.length(); j++) {
                            JSONObject inn = innings.getJSONObject(j);
                            sg.awayInnings.add(inn.getJSONObject("away").optInt("runs", -1));
                            sg.homeInnings.add(inn.getJSONObject("home").optInt("runs", -1));
                        }
                    }
                    JSONObject awayTotals = ls.optJSONObject("teams") != null
                            ? ls.getJSONObject("teams").optJSONObject("away") : null;
                    JSONObject homeTotals = ls.optJSONObject("teams") != null
                            ? ls.getJSONObject("teams").optJSONObject("home") : null;
                    if (awayTotals != null) {
                        sg.awayHits   = awayTotals.optInt("hits", 0);
                        sg.awayErrors = awayTotals.optInt("errors", 0);
                    }
                    if (homeTotals != null) {
                        sg.homeHits   = homeTotals.optInt("hits", 0);
                        sg.homeErrors = homeTotals.optInt("errors", 0);
                    }
                    int inningNum = ls.optInt("currentInning", 0);
                    String inningHalf = ls.optString("inningHalf", "");
                    sg.isTopInning = ls.optBoolean("isTopInning", true);
                    if (sg.isFinal) {
                        sg.currentInning = "FINAL";
                    } else if (inningNum > 0) {
                        sg.currentInning = inningHalf.toUpperCase() + " " + ordinal(inningNum);
                    }

                    // Live game state: count, batter, pitcher, baserunners
                    if (sg.isLive) {
                        sg.balls   = ls.optInt("balls", 0);
                        sg.strikes = ls.optInt("strikes", 0);
                        sg.outs    = ls.optInt("outs", 0);
                        JSONObject offense = ls.optJSONObject("offense");
                        JSONObject defense = ls.optJSONObject("defense");
                        if (offense != null) {
                            JSONObject batter = offense.optJSONObject("batter");
                            if (batter != null) sg.batterName = batter.optString("fullName", "");
                            sg.runnerOnFirst  = offense.optJSONObject("first")  != null;
                            sg.runnerOnSecond = offense.optJSONObject("second") != null;
                            sg.runnerOnThird  = offense.optJSONObject("third")  != null;
                        }
                        if (defense != null) {
                            JSONObject pitcher = defense.optJSONObject("pitcher");
                            if (pitcher != null) sg.pitcherName = pitcher.optString("fullName", "");
                        }
                    }
                }

                // Pass raw UTC ISO string to frontend for local-timezone display
                String gameDate = g.optString("gameDate", "");
                if (!gameDate.isEmpty() && !sg.isLive && !sg.isFinal) {
                    sg.status = gameDate; // frontend will parse and format in user's local TZ
                }

                sg.tvNetwork = extractTvNetwork(g);
                games.add(sg);
            }
        } catch (Exception e) {
            log.error("Error fetching scoreboard for division {}: {}", division, e.getMessage(), e);
        }
        return games;
    }

    private String ordinal(int n) {
        return switch (n) {
            case 1 -> "1ST"; case 2 -> "2ND"; case 3 -> "3RD";
            default -> n + "TH";
        };
    }

    public WorldSeriesResult getWorldSeries(String yearStr) {
        WorldSeriesResult result = new WorldSeriesResult();
        result.year = yearStr.trim();
        try {
            String url = "https://statsapi.mlb.com/api/v1/schedule?sportId=1&season="
                    + result.year + "&gameType=W&hydrate=team";
            JSONObject json = new JSONObject(get(url));
            JSONArray dates = json.optJSONArray("dates");
            if (dates == null || dates.isEmpty()) {
                result.error = "No World Series data found for " + result.year + ".";
                return result;
            }

            // Collect all WS games and find the clinching game (highest seriesGameNumber)
            JSONObject clincher = null;
            int maxGame = 0;
            for (int i = 0; i < dates.length(); i++) {
                JSONArray games = dates.getJSONObject(i).optJSONArray("games");
                if (games == null) continue;
                for (int j = 0; j < games.length(); j++) {
                    JSONObject g = games.getJSONObject(j);
                    int gameNum = g.optInt("seriesGameNumber", 0);
                    if (gameNum > maxGame) { maxGame = gameNum; clincher = g; }
                }
            }
            if (clincher == null) {
                result.error = "Could not determine World Series winner for " + result.year + ".";
                return result;
            }

            JSONObject away = clincher.getJSONObject("teams").getJSONObject("away");
            JSONObject home = clincher.getJSONObject("teams").getJSONObject("home");
            String awayName = away.getJSONObject("team").getString("name");
            String homeName = home.getJSONObject("team").getString("name");
            int awayScore = away.optInt("score", 0);
            int homeScore = home.optInt("score", 0);
            boolean awayWon = awayScore > homeScore;

            // Count wins for each side across all games
            int awayWins = 0, homeWins = 0;
            for (int i = 0; i < dates.length(); i++) {
                JSONArray games = dates.getJSONObject(i).optJSONArray("games");
                if (games == null) continue;
                for (int j = 0; j < games.length(); j++) {
                    JSONObject g = games.getJSONObject(j);
                    JSONObject a = g.getJSONObject("teams").getJSONObject("away");
                    JSONObject h = g.getJSONObject("teams").getJSONObject("home");
                    String state = g.getJSONObject("status").getString("detailedState");
                    if (!state.equals("Final") && !state.equals("Game Over")) continue;
                    if (a.optInt("score", 0) > h.optInt("score", 0)) awayWins++;
                    else homeWins++;
                }
            }

            result.winner   = awayWon ? awayName : homeName;
            result.loser    = awayWon ? homeName : awayName;
            result.winnerId = awayWon
                    ? away.getJSONObject("team").optInt("id", 0)
                    : home.getJSONObject("team").optInt("id", 0);

            // Count wins per team name (home/away flips across games)
            int winnerWins = 0, loserWins = 0;
            for (int i = 0; i < dates.length(); i++) {
                JSONArray games = dates.getJSONObject(i).optJSONArray("games");
                if (games == null) continue;
                for (int j = 0; j < games.length(); j++) {
                    JSONObject g = games.getJSONObject(j);
                    JSONObject a = g.getJSONObject("teams").getJSONObject("away");
                    JSONObject h = g.getJSONObject("teams").getJSONObject("home");
                    String state = g.getJSONObject("status").getString("detailedState");
                    if (!state.equals("Final") && !state.equals("Game Over")) continue;
                    int aScore = a.optInt("score", 0);
                    int hScore = h.optInt("score", 0);
                    String winningTeam = aScore > hScore
                            ? a.getJSONObject("team").getString("name")
                            : h.getJSONObject("team").getString("name");
                    if (winningTeam.equals(result.winner)) winnerWins++;
                    else loserWins++;
                }
            }
            result.seriesResult = winnerWins + "-" + loserWins;
            result.clinchDate = clincher.optString("officialDate", "");
        } catch (Exception e) {
            result.error = "Error fetching World Series data: " + e.getMessage();
        }
        return result;
    }

    public StandingsResponse getStandings() {
        StandingsResponse response = new StandingsResponse();
        response.divisions = new ArrayList<>();
        try {
            int year = java.time.Year.now().getValue();
            String url = "https://statsapi.mlb.com/api/v1/standings?leagueId=103,104&season=" + year
                    + "&standingsTypes=regularSeason&hydrate=team,division,league";
            JSONObject json = new JSONObject(get(url));
            JSONArray records = json.optJSONArray("records");
            if (records == null) {
                response.error = "No standings available.";
                return response;
            }

            // Order: AL East, AL Central, AL West, NL East, NL Central, NL West
            List<StandingsResponse.DivisionStandings> al = new ArrayList<>();
            List<StandingsResponse.DivisionStandings> nl = new ArrayList<>();

            for (int i = 0; i < records.length(); i++) {
                JSONObject rec = records.getJSONObject(i);
                String divName = rec.getJSONObject("division").getString("name");
                String lgName  = rec.getJSONObject("league").getString("name");

                StandingsResponse.DivisionStandings div = new StandingsResponse.DivisionStandings();
                div.division = divName;
                div.league   = lgName;
                div.teams    = new ArrayList<>();

                JSONArray teamRecords = rec.optJSONArray("teamRecords");
                if (teamRecords != null) {
                    for (int j = 0; j < teamRecords.length(); j++) {
                        JSONObject tr = teamRecords.getJSONObject(j);
                        StandingsResponse.TeamStanding ts = new StandingsResponse.TeamStanding();
                        ts.teamName     = tr.getJSONObject("team").getString("name");
                        ts.teamId       = tr.getJSONObject("team").optInt("id", 0);
                        ts.wins         = tr.optInt("wins", 0);
                        ts.losses       = tr.optInt("losses", 0);
                        ts.pct          = tr.optString("winningPercentage", ".000");
                        ts.gb           = tr.optString("gamesBack", "-");
                        ts.wcGb         = tr.optString("wildCardGamesBack", "-");
                        ts.divisionRank = tr.optInt("divisionRank", 0);
                        ts.leagueRank   = tr.optInt("leagueRank", 0);
                        ts.runDiff      = tr.optInt("runDifferential", 0);
                        JSONObject streak = tr.optJSONObject("streak");
                        ts.streak = streak != null ? streak.optString("streakCode", "-") : "-";
                        div.teams.add(ts);
                    }
                }

                if (lgName.contains("American")) al.add(div);
                else nl.add(div);
            }
            // Sort each league: East, Central, West
            al.sort((a, b) -> divOrder(a.division) - divOrder(b.division));
            nl.sort((a, b) -> divOrder(a.division) - divOrder(b.division));
            response.divisions.addAll(al);
            response.divisions.addAll(nl);
        } catch (Exception e) {
            response.error = "Error fetching standings: " + e.getMessage();
        }
        return response;
    }

    private int divOrder(String name) {
        if (name.contains("East"))    return 0;
        if (name.contains("Central")) return 1;
        return 2;
    }

    public LiveGameDetail getLiveGame(int gamePk) {
        LiveGameDetail detail = new LiveGameDetail();
        detail.awayBatters  = new ArrayList<>();
        detail.homeBatters  = new ArrayList<>();
        detail.awayPitchers = new ArrayList<>();
        detail.homePitchers = new ArrayList<>();
        try {
            String url = "https://statsapi.mlb.com/api/v1/game/" + gamePk + "/boxscore";
            JSONObject box = new JSONObject(get(url));
            JSONObject teams = box.getJSONObject("teams");

            // Determine current batter, on-deck batter, and pitcher from linescore
            int currentBatterId = -1;
            int onDeckBatterId  = -1;
            String currentPitcherName = "";
            try {
                String lsUrl = "https://statsapi.mlb.com/api/v1/game/" + gamePk + "/linescore";
                JSONObject ls = new JSONObject(get(lsUrl));
                JSONObject offense = ls.optJSONObject("offense");
                JSONObject defense = ls.optJSONObject("defense");
                if (offense != null) {
                    JSONObject batter = offense.optJSONObject("batter");
                    if (batter != null) currentBatterId = batter.optInt("id", -1);
                    JSONObject onDeck = offense.optJSONObject("onDeck");
                    if (onDeck != null) onDeckBatterId = onDeck.optInt("id", -1);
                }
                if (defense != null) {
                    JSONObject pitcher = defense.optJSONObject("pitcher");
                    if (pitcher != null) currentPitcherName = pitcher.optString("fullName", "");
                }
            } catch (Exception ignored) {}

            for (String side : new String[]{"away", "home"}) {
                JSONObject team = teams.getJSONObject(side);
                JSONObject players = team.getJSONObject("players");
                String teamName = team.getJSONObject("team").optString("name", side);
                if (side.equals("away")) detail.awayName = teamName;
                else detail.homeName = teamName;

                // Batting order — collect all batters with a battingOrder field, sorted by it
                List<LiveGameDetail.BatterLine> sideList = new ArrayList<>();
                JSONArray batters = team.optJSONArray("batters");
                if (batters != null) {
                    for (int i = 0; i < batters.length(); i++) {
                        int pid = batters.getInt(i);
                        JSONObject p = players.optJSONObject("ID" + pid);
                        if (p == null) continue;
                        JSONObject stats = p.optJSONObject("stats");
                        if (stats == null) continue;
                        JSONObject bat = stats.optJSONObject("batting");
                        if (bat == null) continue;
                        int battingOrder = p.optInt("battingOrder", 0);
                        if (battingOrder == 0) continue; // not in lineup

                        String pos = "";
                        JSONArray allPos = p.optJSONArray("allPositions");
                        if (allPos != null && allPos.length() > 0) {
                            pos = allPos.getJSONObject(0).optString("abbreviation", "");
                        } else if (p.optJSONObject("position") != null) {
                            pos = p.getJSONObject("position").optString("abbreviation", "");
                        }

                        LiveGameDetail.BatterLine bl = new LiveGameDetail.BatterLine();
                        bl.name           = p.getJSONObject("person").optString("fullName", "");
                        bl.position       = pos;
                        bl.battingOrder   = battingOrder;
                        bl.isCurrentBatter = (pid == currentBatterId);
                        bl.isOnDeck       = (pid == onDeckBatterId);
                        bl.ab  = bat.optInt("atBats", 0);
                        bl.h   = bat.optInt("hits", 0);
                        bl.hr  = bat.optInt("homeRuns", 0);
                        bl.rbi = bat.optInt("rbi", 0);
                        bl.bb  = bat.optInt("baseOnBalls", 0);
                        bl.k   = bat.optInt("strikeOuts", 0);
                        bl.r   = bat.optInt("runs", 0);
                        JSONObject seasonBat = p.optJSONObject("seasonStats") != null
                                ? p.getJSONObject("seasonStats").optJSONObject("batting") : null;
                        bl.avg = seasonBat != null ? seasonBat.optString("avg", ".---") : ".---";
                        sideList.add(bl);
                    }
                }
                // Sort by battingOrder (100, 200, ...) then substitutes after (1000+)
                sideList.sort((a, b) -> Integer.compare(a.battingOrder, b.battingOrder));
                if (side.equals("away")) detail.awayBatters = sideList;
                else detail.homeBatters = sideList;

                // Pitchers in order used
                JSONArray pitchers = team.optJSONArray("pitchers");
                if (pitchers != null) {
                    for (int i = 0; i < pitchers.length(); i++) {
                        JSONObject p = players.optJSONObject("ID" + pitchers.getInt(i));
                        if (p == null) continue;
                        JSONObject stats = p.optJSONObject("stats");
                        if (stats == null) continue;
                        JSONObject pit = stats.optJSONObject("pitching");
                        if (pit == null) continue;
                        LiveGameDetail.PitcherLine pl = new LiveGameDetail.PitcherLine();
                        pl.name    = p.getJSONObject("person").optString("fullName", "");
                        pl.ip      = pit.optString("inningsPitched", "0.0");
                        pl.h       = pit.optInt("hits", 0);
                        pl.er      = pit.optInt("earnedRuns", 0);
                        pl.bb      = pit.optInt("baseOnBalls", 0);
                        pl.k       = pit.optInt("strikeOuts", 0);
                        pl.pitches = pit.optInt("numberOfPitches", 0);
                        JSONObject seasonPit = p.optJSONObject("seasonStats") != null
                                ? p.getJSONObject("seasonStats").optJSONObject("pitching") : null;
                        pl.era = seasonPit != null ? seasonPit.optString("era", "-.-") : "-.-";
                        pl.isCurrent = !currentPitcherName.isEmpty() && pl.name.equals(currentPitcherName);
                        if (side.equals("away")) detail.awayPitchers.add(pl);
                        else detail.homePitchers.add(pl);
                    }
                }
            }
        } catch (Exception e) {
            log.error("Error fetching live game detail for gamePk {}: {}", gamePk, e.getMessage(), e);
        }
        return detail;
    }

    public GamePlayFeed getPlayFeed(int gamePk) {
        GamePlayFeed feed = new GamePlayFeed();
        feed.recentPlays  = new ArrayList<>();
        feed.scoringPlays = new ArrayList<>();
        try {
            String url = "https://statsapi.mlb.com/api/v1/game/" + gamePk + "/winProbability";
            JSONArray plays = new JSONArray(get(url));

            // Current win probability from last play
            if (plays.length() > 0) {
                JSONObject last = plays.getJSONObject(plays.length() - 1);
                feed.homeWinProbability = last.optDouble("homeTeamWinProbability", 50);
                feed.awayWinProbability = last.optDouble("awayTeamWinProbability", 50);
            } else {
                feed.homeWinProbability = 50;
                feed.awayWinProbability = 50;
            }

            // Collect all plays into items
            List<GamePlayFeed.PlayItem> all = new ArrayList<>();
            for (int i = 0; i < plays.length(); i++) {
                JSONObject p = plays.getJSONObject(i);
                JSONObject result = p.optJSONObject("result");
                JSONObject about  = p.optJSONObject("about");
                if (result == null || about == null) continue;

                GamePlayFeed.PlayItem item = new GamePlayFeed.PlayItem();
                item.description       = result.optString("description", "");
                item.event             = result.optString("event", "");
                item.inning            = about.optInt("inning", 0);
                item.halfInning        = about.optString("halfInning", "top");
                item.awayScore         = result.optInt("awayScore", 0);
                item.homeScore         = result.optInt("homeScore", 0);
                item.rbi               = result.optInt("rbi", 0);
                item.isScoringPlay     = about.optBoolean("isScoringPlay", false);
                item.homeWinProbability = p.optDouble("homeTeamWinProbability", 50);
                item.awayWinProbability = p.optDouble("awayTeamWinProbability", 50);
                all.add(item);

                if (item.isScoringPlay) feed.scoringPlays.add(item);
            }

            // Last 8 plays for recent feed
            int start = Math.max(0, all.size() - 8);
            for (int i = all.size() - 1; i >= start; i--) {
                feed.recentPlays.add(all.get(i));
            }
        } catch (Exception e) {
            log.error("Error fetching play feed for gamePk {}: {}", gamePk, e.getMessage(), e);
        }
        return feed;
    }

    public TeamScheduleResponse getTeamSchedule(int teamId) {
        TeamScheduleResponse resp = new TeamScheduleResponse();
        resp.games = new ArrayList<>();
        try {
            String season = String.valueOf(Year.now().getValue());
            String url = "https://statsapi.mlb.com/api/v1/schedule?sportId=1&teamId=" + teamId
                    + "&season=" + season + "&gameType=R&hydrate=team,linescore,broadcasts";
            JSONObject data = new JSONObject(get(url));
            JSONArray dates = data.optJSONArray("dates");
            if (dates == null) return resp;

            int wins = 0, losses = 0;
            for (int i = 0; i < dates.length(); i++) {
                JSONArray games = dates.getJSONObject(i).optJSONArray("games");
                if (games == null) continue;
                for (int j = 0; j < games.length(); j++) {
                    JSONObject g = games.getJSONObject(j);
                    JSONObject away = g.getJSONObject("teams").getJSONObject("away");
                    JSONObject home = g.getJSONObject("teams").getJSONObject("home");
                    JSONObject awayTeam = away.getJSONObject("team");
                    JSONObject homeTeam = home.getJSONObject("team");

                    boolean isHome = homeTeam.optInt("id") == teamId;
                    JSONObject myTeam = isHome ? home : away;
                    JSONObject oppTeam = isHome ? away : home;

                    // Set team name/abbrev from first game
                    if (resp.teamName == null) {
                        JSONObject myT = isHome ? homeTeam : awayTeam;
                        resp.teamId     = teamId;
                        resp.teamName   = myT.optString("name", "");
                        resp.teamAbbrev = myT.optString("abbreviation", "");
                    }

                    JSONObject oppT = isHome ? awayTeam : homeTeam;
                    TeamScheduleResponse.ScheduleGame sg = new TeamScheduleResponse.ScheduleGame();
                    sg.date          = g.optString("officialDate", "");
                    sg.gameTime      = g.optString("gameDate", "");
                    sg.opponentId    = oppT.optInt("id");
                    sg.opponentName  = oppT.optString("name", "");
                    sg.opponentAbbrev = oppT.optString("abbreviation", "");
                    sg.isHome        = isHome;

                    String state = g.getJSONObject("status").optString("detailedState", "");
                    // Skip postponed/cancelled games entirely
                    if (state.equals("Postponed") || state.equals("Cancelled") || state.equals("Suspended")) continue;

                    boolean isFinal = state.equals("Final") || state.equals("Game Over");
                    boolean isLive  = state.equals("In Progress") || state.contains("Delayed");

                    if (isFinal) {
                        sg.teamScore     = myTeam.optInt("score", 0);
                        sg.opponentScore = oppTeam.optInt("score", 0);
                        boolean won = Boolean.TRUE.equals(myTeam.opt("isWinner"));
                        sg.result = won ? "W" : "L";
                        if (won) wins++; else losses++;
                        sg.teamWins   = wins;
                        sg.teamLosses = losses;
                    } else if (isLive) {
                        sg.teamScore     = myTeam.optInt("score", 0);
                        sg.opponentScore = oppTeam.optInt("score", 0);
                        sg.result = "Live";
                    } else {
                        sg.result = "Upcoming";
                    }
                    sg.tvNetwork = extractTvNetwork(g);
                    resp.games.add(sg);
                }
            }
            resp.wins   = wins;
            resp.losses = losses;
        } catch (Exception e) {
            log.error("Error fetching team schedule for teamId {}: {}", teamId, e.getMessage(), e);
        }
        return resp;
    }

    public PlayoffPicture getPlayoffPicture() {
        PlayoffPicture picture = new PlayoffPicture();
        picture.leagues = new ArrayList<>();
        try {
            String season = String.valueOf(Year.now().getValue());
            // Get division leaders (seed 1-3) and wild card rankings (seed 4-6)
            String divUrl = "https://statsapi.mlb.com/api/v1/standings?leagueId=103,104&season=" + season
                    + "&standingsTypes=regularSeason&hydrate=team,division,league";
            String wcUrl  = "https://statsapi.mlb.com/api/v1/standings?leagueId=103,104&season=" + season
                    + "&standingsTypes=wildCard&hydrate=team,division,league";

            JSONArray divRecords = new JSONObject(get(divUrl)).optJSONArray("records");
            JSONArray wcRecords  = new JSONObject(get(wcUrl)).optJSONArray("records");

            // Group division records by league
            java.util.Map<Integer, List<JSONObject>> divByLeague = new java.util.HashMap<>();
            if (divRecords != null) {
                for (int i = 0; i < divRecords.length(); i++) {
                    JSONObject rec = divRecords.getJSONObject(i);
                    int leagueId = rec.optJSONObject("league") != null
                            ? rec.getJSONObject("league").optInt("id") : 0;
                    divByLeague.computeIfAbsent(leagueId, k -> new ArrayList<>()).add(rec);
                }
            }

            // Process each league
            for (int[] leagueInfo : new int[][]{{103, 0}, {104, 0}}) {
                int leagueId = leagueInfo[0];
                PlayoffPicture.LeaguePlayoff lp = new PlayoffPicture.LeaguePlayoff();
                lp.leagueName  = leagueId == 103 ? "American League" : "National League";
                lp.leagueShort = leagueId == 103 ? "AL" : "NL";
                lp.seeds = new ArrayList<>();

                // Seeds 1-3: division leaders
                List<JSONObject> divs = divByLeague.getOrDefault(leagueId, new ArrayList<>());
                // Sort East/Central/West
                divs.sort((a, b) -> {
                    String an = a.optJSONObject("division") != null ? a.getJSONObject("division").optString("name","") : "";
                    String bn = b.optJSONObject("division") != null ? b.getJSONObject("division").optString("name","") : "";
                    return Integer.compare(divOrder(an), divOrder(bn));
                });
                int seed = 1;
                for (JSONObject divRec : divs) {
                    JSONArray teams = divRec.optJSONArray("teamRecords");
                    if (teams == null || teams.isEmpty()) continue;
                    JSONObject t = teams.getJSONObject(0); // leader
                    PlayoffPicture.PlayoffSeed ps = buildSeed(seed++, t, divRec.optJSONObject("division"));
                    lp.seeds.add(ps);
                }

                // Seeds 4-6: wild card
                if (wcRecords != null) {
                    for (int i = 0; i < wcRecords.length(); i++) {
                        JSONObject wcRec = wcRecords.getJSONObject(i);
                        int lid = wcRec.optJSONObject("league") != null
                                ? wcRec.getJSONObject("league").optInt("id") : 0;
                        if (lid != leagueId) continue;
                        JSONArray teams = wcRec.optJSONArray("teamRecords");
                        if (teams == null) continue;
                        // Find WC teams (not div leaders), take top 3
                        int wcCount = 0;
                        for (int j = 0; j < teams.length() && wcCount < 3; j++) {
                            JSONObject t = teams.getJSONObject(j);
                            if (!t.optBoolean("divisionLeader", false)) {
                                PlayoffPicture.PlayoffSeed ps = buildSeed(seed++, t, null);
                                lp.seeds.add(ps);
                                wcCount++;
                            }
                        }
                        break;
                    }
                }
                picture.leagues.add(lp);
            }
        } catch (Exception e) {
            log.error("Error fetching playoff picture: {}", e.getMessage(), e);
        }
        return picture;
    }

    public RosterResponse getRoster(int teamId) {
        RosterResponse resp = new RosterResponse();
        resp.pitchers   = new ArrayList<>();
        resp.catchers   = new ArrayList<>();
        resp.infielders = new ArrayList<>();
        resp.outfielders= new ArrayList<>();
        resp.dh         = new ArrayList<>();
        try {
            // Fetch with hitting stats (works for all players; pitchers will have empty splits)
            String hitUrl = "https://statsapi.mlb.com/api/v1/teams/" + teamId
                + "/roster?rosterType=active&hydrate=person(stats(type=season,group=hitting))";
            // Fetch with pitching stats separately
            String pitUrl = "https://statsapi.mlb.com/api/v1/teams/" + teamId
                + "/roster?rosterType=active&hydrate=person(stats(type=season,group=pitching))";

            JSONArray hitRoster = new JSONObject(get(hitUrl)).optJSONArray("roster");
            JSONArray pitRoster = new JSONObject(get(pitUrl)).optJSONArray("roster");
            if (hitRoster == null) return resp;

            // Build pitching stat map by person id
            java.util.Map<Integer, JSONObject> pitStats = new java.util.HashMap<>();
            if (pitRoster != null) {
                for (int i = 0; i < pitRoster.length(); i++) {
                    JSONObject entry = pitRoster.getJSONObject(i);
                    JSONObject person = entry.optJSONObject("person");
                    if (person == null) continue;
                    int pid = person.optInt("id");
                    JSONArray statsArr = person.optJSONArray("stats");
                    if (statsArr != null) {
                        for (int s = 0; s < statsArr.length(); s++) {
                            JSONObject statObj = statsArr.getJSONObject(s);
                            JSONArray splits = statObj.optJSONArray("splits");
                            if (splits != null && !splits.isEmpty()) {
                                JSONObject stat = splits.getJSONObject(0).optJSONObject("stat");
                                if (stat != null) pitStats.put(pid, stat);
                            }
                        }
                    }
                }
            }

            for (int i = 0; i < hitRoster.length(); i++) {
                JSONObject entry = hitRoster.getJSONObject(i);
                JSONObject person = entry.optJSONObject("person");
                if (person == null) continue;

                RosterResponse.Player p = new RosterResponse.Player();
                p.id           = person.optInt("id");
                p.name         = person.optString("fullName","");
                p.jerseyNumber = entry.optString("jerseyNumber","");
                p.age          = person.optInt("currentAge", 0);
                p.height       = person.optString("height","");
                p.weight       = person.optInt("weight", 0);
                p.bats         = person.optJSONObject("batSide") != null
                    ? person.getJSONObject("batSide").optString("code","") : "";
                p.throws_      = person.optJSONObject("pitchHand") != null
                    ? person.getJSONObject("pitchHand").optString("code","") : "";

                JSONObject pos = entry.optJSONObject("position");
                p.position      = pos != null ? pos.optString("name","")         : "";
                p.positionAbbrev= pos != null ? pos.optString("abbreviation","") : "";
                String posType  = pos != null ? pos.optString("type","")          : "";
                p.isPitcher     = "Pitcher".equals(posType);

                // Hitting stats
                JSONArray statsArr = person.optJSONArray("stats");
                if (statsArr != null && !statsArr.isEmpty()) {
                    JSONArray splits = statsArr.getJSONObject(0).optJSONArray("splits");
                    if (splits != null && !splits.isEmpty()) {
                        JSONObject stat = splits.getJSONObject(0).optJSONObject("stat");
                        if (stat != null) {
                            p.avg        = stat.optString("avg",".---");
                            p.ops        = stat.optString("ops",".---");
                            p.hr         = stat.optInt("homeRuns",0);
                            p.rbi        = stat.optInt("rbi",0);
                            p.sb         = stat.optInt("stolenBases",0);
                            p.gamesPlayed= stat.optInt("gamesPlayed",0);
                        }
                    }
                }

                // Pitching stats (from separate call)
                if (p.isPitcher) {
                    JSONObject pStat = pitStats.get(p.id);
                    if (pStat != null) {
                        p.era    = pStat.optString("era","-.--");
                        p.whip   = pStat.optString("whip","-.--");
                        double outs = pStat.optDouble("outs", 0);
                        int inn = (int)(outs / 3), rem = (int)(outs % 3);
                        p.ip     = inn + "." + rem;
                        p.wins   = pStat.optString("wins","0");
                        p.losses = pStat.optString("losses","0");
                        p.saves  = pStat.optInt("saves",0);
                        p.so     = pStat.optInt("strikeOuts",0);
                        p.gamesPlayed = pStat.optInt("gamesPlayed",0);
                    }
                }

                String abbr = p.positionAbbrev;
                if (p.isPitcher)                                                          resp.pitchers.add(p);
                else if ("C".equals(abbr))                                                resp.catchers.add(p);
                else if ("DH".equals(abbr))                                               resp.dh.add(p);
                else if ("LF".equals(abbr)||"CF".equals(abbr)||"RF".equals(abbr)||"OF".equals(abbr))
                                                                                          resp.outfielders.add(p);
                else                                                                      resp.infielders.add(p);
            }

            // Team info
            JSONObject teamJson = new JSONObject(get("https://statsapi.mlb.com/api/v1/teams/" + teamId));
            JSONArray teams = teamJson.optJSONArray("teams");
            if (teams != null && !teams.isEmpty()) {
                JSONObject t = teams.getJSONObject(0);
                resp.teamId    = t.optInt("id", teamId);
                resp.teamName  = t.optString("name","");
                resp.teamAbbrev= t.optString("abbreviation","");
            }
        } catch (Exception e) {
            log.error("Error fetching roster teamId={}", teamId, e);
        }
        return resp;
    }

    public List<LeaderboardEntry> getLeaderboard(String group, String sortStat, int limit) {
        List<LeaderboardEntry> entries = new ArrayList<>();
        try {
            int season = java.time.LocalDate.now(java.time.ZoneId.of("America/New_York")).getYear();
            // Rate stats require qualified players (ERA, WHIP, AVG, OBP, SLG, OPS).
            // Counting stats (saves, HR, RBI, SO, etc.) must use playerPool=all — closers and
            // part-time players never meet the innings/PA thresholds for "qualified".
            boolean isRateStat = sortStat.equals("earnedRunAverage") || sortStat.equals("whip")
                || sortStat.equals("battingAverage") || sortStat.equals("onBasePercentage")
                || sortStat.equals("sluggingPercentage") || sortStat.equals("onBasePlusSlugging");
            String playerPool = isRateStat ? "qualified" : "all";
            String url = "https://statsapi.mlb.com/api/v1/stats?stats=season&group=" + group
                + "&season=" + season + "&limit=" + limit + "&sortStat=" + sortStat
                + "&playerPool=" + playerPool;
            JSONObject json = new JSONObject(get(url));
            JSONArray statsArr = json.optJSONArray("stats");
            if (statsArr == null || statsArr.isEmpty()) return entries;
            JSONArray splits = statsArr.getJSONObject(0).optJSONArray("splits");
            if (splits == null) return entries;
            for (int i = 0; i < splits.length(); i++) {
                JSONObject split = splits.getJSONObject(i);
                LeaderboardEntry e = new LeaderboardEntry();
                e.rank       = i + 1;
                JSONObject player = split.optJSONObject("player");
                JSONObject team   = split.optJSONObject("team");
                JSONObject stat   = split.optJSONObject("stat");
                if (player == null || stat == null) continue;
                e.playerId   = player.optInt("id");
                e.playerName = player.optString("fullName","");
                if (team != null) {
                    e.teamId     = team.optInt("id");
                    e.teamName   = team.optString("name","");
                    e.teamAbbrev = team.optString("abbreviation","");
                }
                // Format stat value based on category
                e.statValue = switch (sortStat) {
                    case "battingAverage","sluggingPercentage","onBasePercentage","onBasePlusSlugging"
                        -> stat.optString(statJsonKey(sortStat), "--");
                    case "earnedRunAverage","whip"
                        -> stat.optString(statJsonKey(sortStat), "--");
                    default -> String.valueOf(stat.optInt(statJsonKey(sortStat), 0));
                };
                entries.add(e);
            }
        } catch (Exception ex) {
            log.error("Error fetching leaderboard group={} stat={}", group, sortStat, ex);
        }
        return entries;
    }

    private String statJsonKey(String sortStat) {
        return switch (sortStat) {
            case "battingAverage"      -> "avg";
            case "sluggingPercentage"  -> "slg";
            case "onBasePercentage"    -> "obp";
            case "onBasePlusSlugging"  -> "ops";
            case "homeRuns"            -> "homeRuns";
            case "runsBattedIn"        -> "rbi";
            case "stolenBases"         -> "stolenBases";
            case "earnedRunAverage"    -> "era";
            case "whip"                -> "whip";
            case "strikeOuts"          -> "strikeOuts";
            case "wins"                -> "wins";
            case "saves"               -> "saves";
            case "inningsPitched"      -> "inningsPitched";
            default                    -> sortStat;
        };
    }

    private static final String[] FUN_FACTS = {
        "Babe Ruth hit 714 home runs in his career — a record that stood for 39 years until Hank Aaron broke it in 1974.",
        "Nolan Ryan pitched seven no-hitters, more than any other pitcher in MLB history.",
        "Cal Ripken Jr. played 2,632 consecutive games, breaking Lou Gehrig's 'Iron Man' record in 1995.",
        "The shortest game in MLB history lasted just 51 minutes — the Asheville Tourists vs. Winston-Salem in 1916.",
        "Ichiro Suzuki holds the single-season hit record with 262 hits in 2004.",
        "The first night game in MLB history was played on May 24, 1935, at Crosley Field in Cincinnati.",
        "Ted Williams batted .406 in 1941 — the last player to hit .400 over a full season.",
        "The New York Yankees have won 27 World Series championships, more than any other franchise.",
        "Cy Young won 511 games in his career — a record so unbreakable that MLB named its top pitching award after him.",
        "Joe DiMaggio's 56-game hitting streak in 1941 is considered one of the most unbreakable records in sports.",
        "The Tampa Bay Rays once had 9 players hit home runs in a single game against the Yankees in 2019.",
        "The longest game by innings in MLB history went 26 innings — Brooklyn vs. Boston in 1920.",
        "Barry Bonds holds the single-season home run record with 73 in 2001.",
        "Rickey Henderson stole 130 bases in 1982, setting the all-time single-season record.",
        "The first World Series was played in 1903 between the Boston Americans and Pittsburgh Pirates.",
        "Mariano Rivera is the only player unanimously inducted into the Hall of Fame on the first ballot.",
        "MLB uses approximately 900,000 baseballs per season — each one lasts about 6 pitches.",
        "Roger Clemens struck out 20 batters in a single game — a feat he accomplished twice.",
        "The Colorado Rockies sit at 5,280 feet elevation, giving batted balls roughly 9% more distance.",
        "The 1994 season was cancelled due to a strike — no World Series was played for the first time since 1904.",
        "Pete Rose holds the all-time MLB hit record with 4,256 hits across his career.",
        "Jackie Robinson broke the MLB color barrier on April 15, 1947, debuting for the Brooklyn Dodgers.",
        "The longest hitting streak by a position player in a single season is Joe DiMaggio's 56 games in 1941.",
        "The 1919 Black Sox scandal saw eight Chicago White Sox players accused of intentionally losing the World Series.",
        "Dock Ellis threw a no-hitter on June 12, 1970, claiming he was under the influence of LSD at the time.",
    };

    public java.util.Map<String, Object> getOnThisDay(int month, int day) {
        java.util.Map<String, Object> result = new java.util.LinkedHashMap<>();
        List<OnThisDayItem> items = new ArrayList<>();

        // Years to query: postseason winners, milestones, + recent 5 years
        int currentYear = java.time.LocalDate.now(java.time.ZoneId.of("America/New_York")).getYear();
        java.util.Set<Integer> yearsToCheck = new java.util.LinkedHashSet<>();
        // Recent years
        for (int y = currentYear - 1; y >= Math.max(currentYear - 5, 1980); y--) yearsToCheck.add(y);
        // Classic championship / notable years
        for (int y : new int[]{2024,2023,2022,2021,2020,2019,2018,2017,2016,2015,2013,2011,
                                2007,2004,2001,2000,1998,1995,1993,1991,1988,1986,1984,1982,
                                1980,1977,1975,1969,1960,1955,1951,1947,1941,1935,1927})
            yearsToCheck.add(y);

        String gameTypes = (month >= 9) ? "W,F,L,D,C,R" : "W,F,L,D,C,R";
        for (int year : yearsToCheck) {
            if (year >= currentYear) continue;
            String dateStr = String.format("%d-%02d-%02d", year, month, day);
            try {
                String url = "https://statsapi.mlb.com/api/v1/schedule?sportId=1&date=" + dateStr
                    + "&gameTypes=" + gameTypes + "&hydrate=team";
                JSONObject json = new JSONObject(get(url));
                if (json.optInt("totalGames", 0) == 0) continue;
                JSONArray dates = json.optJSONArray("dates");
                if (dates == null || dates.isEmpty()) continue;
                JSONArray games = dates.getJSONObject(0).optJSONArray("games");
                if (games == null) continue;
                for (int i = 0; i < games.length(); i++) {
                    JSONObject g = games.getJSONObject(i);
                    String gType = g.optString("gameType", "R");
                    boolean isPost = !gType.equals("R") && !gType.equals("E") && !gType.equals("S") && !gType.equals("A");

                    // For regular season: only include if it's from a notable year we deliberately chose
                    // and skip if we already have 12+ items
                    if (!isPost && items.size() >= 12) continue;
                    if (!isPost && items.stream().anyMatch(x -> x.year == year)) continue; // one RS game per year max

                    JSONObject awayTeam = g.getJSONObject("teams").getJSONObject("away").optJSONObject("team");
                    JSONObject homeTeam = g.getJSONObject("teams").getJSONObject("home").optJSONObject("team");
                    if (awayTeam == null || homeTeam == null) continue;

                    String status = g.getJSONObject("status").optString("detailedState","");
                    if (!status.equals("Final") && !status.equals("Game Over")) continue;

                    OnThisDayItem item = new OnThisDayItem();
                    item.year             = year;
                    item.gameType         = gType;
                    item.isPostseason     = isPost;
                    item.description      = g.optString("description", isPost ? "Postseason" : "Regular Season");
                    item.seriesGameNumber = g.optInt("seriesGameNumber", 0);
                    item.gamesInSeries    = g.optInt("gamesInSeries", 0);
                    item.awayTeam         = awayTeam.optString("name","");
                    item.homeTeam         = homeTeam.optString("name","");
                    item.awayTeamId       = awayTeam.optInt("id",0);
                    item.homeTeamId       = homeTeam.optInt("id",0);
                    item.awayScore        = g.getJSONObject("teams").getJSONObject("away").optInt("score",0);
                    item.homeScore        = g.getJSONObject("teams").getJSONObject("home").optInt("score",0);
                    items.add(item);
                }
            } catch (Exception e) {
                log.debug("OnThisDay skip year={} date={}: {}", year, dateStr, e.getMessage());
            }
        }

        // Sort: postseason first, then by year descending
        items.sort((a, b) -> {
            if (a.isPostseason != b.isPostseason) return a.isPostseason ? -1 : 1;
            return Integer.compare(b.year, a.year);
        });

        // Pick fun fact by day-of-year
        int doy = java.time.LocalDate.of(2024, month, day <= 28 ? day : 28).getDayOfYear();
        String funFact = FUN_FACTS[doy % FUN_FACTS.length];

        result.put("month", month);
        result.put("day", day);
        result.put("games", items.subList(0, Math.min(items.size(), 15)));
        result.put("funFact", funFact);
        result.put("totalFound", items.size());
        return result;
    }

    public List<NewsItem> getNews(String teamId) {
        List<NewsItem> items = new ArrayList<>();
        boolean isTeam = teamId != null && !teamId.isBlank() && !teamId.equals("0");
        try {
            if (isTeam) {
                // Use MLB CMS API for team-specific articles
                String url = "https://dapi.cms.mlbinfra.com/v2/content/en-us/sel-t" + teamId + "-news-list?limit=25";
                log.debug("Fetching team news: {}", url);
                JSONObject json = new JSONObject(get(url));
                JSONArray arr = json.optJSONArray("items");
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject obj = arr.getJSONObject(i);
                        NewsItem item = new NewsItem();
                        item.title = obj.optString("title", "");
                        String slug = obj.optString("slug", "");
                        item.link = slug.isBlank() ? "" : "https://www.mlb.com/news/" + slug;
                        // author from tags
                        JSONArray tags = obj.optJSONArray("tags");
                        if (tags != null) {
                            for (int t = 0; t < tags.length(); t++) {
                                JSONObject tag = tags.getJSONObject(t);
                                if ("customentity.contributor".equals(tag.optString("externalSourceName",""))) {
                                    item.author = tag.optString("title","");
                                    break;
                                }
                            }
                        }
                        if (!item.title.isBlank()) items.add(item);
                    }
                }
            } else {
                // General MLB news via RSS (has images and dates)
                String url = "https://www.mlb.com/feeds/news/rss.xml";
                log.debug("Fetching MLB news RSS");
                String xml = get(url);
                int idx = 0;
                while (items.size() < 25) {
                    int start = xml.indexOf("<item>", idx);
                    if (start < 0) break;
                    int end = xml.indexOf("</item>", start);
                    if (end < 0) break;
                    String block = xml.substring(start, end + 7);
                    idx = end + 7;
                    NewsItem item = new NewsItem();
                    item.title   = extractCdata(block, "title");
                    item.link    = extractTag(block, "link");
                    item.author  = extractTag(block, "dc:creator");
                    item.pubDate = extractTag(block, "pubDate");
                    int imgStart = block.indexOf("<image href=\"");
                    if (imgStart >= 0) {
                        int hrefStart = imgStart + 13;
                        int hrefEnd   = block.indexOf("\"", hrefStart);
                        if (hrefEnd > hrefStart) item.imageUrl = block.substring(hrefStart, hrefEnd);
                    }
                    if (item.title != null && !item.title.isBlank()) items.add(item);
                }
            }
        } catch (Exception e) {
            log.error("Error fetching news teamId={}", teamId, e);
        }
        return items;
    }

    private String extractTag(String xml, String tag) {
        String open  = "<" + tag + ">";
        String close = "</" + tag + ">";
        int s = xml.indexOf(open);
        if (s < 0) return "";
        s += open.length();
        int e = xml.indexOf(close, s);
        return e < 0 ? "" : xml.substring(s, e).trim();
    }

    private String extractCdata(String xml, String tag) {
        String open  = "<" + tag + ">";
        String close = "</" + tag + ">";
        int s = xml.indexOf(open);
        if (s < 0) return "";
        s += open.length();
        int e = xml.indexOf(close, s);
        if (e < 0) return "";
        String raw = xml.substring(s, e).trim();
        if (raw.startsWith("<![CDATA[") && raw.endsWith("]]>")) {
            raw = raw.substring(9, raw.length() - 3).trim();
        }
        return raw;
    }

    private PlayoffPicture.PlayoffSeed buildSeed(int seed, JSONObject t, JSONObject division) {
        PlayoffPicture.PlayoffSeed ps = new PlayoffPicture.PlayoffSeed();
        ps.seed          = seed;
        ps.teamId        = t.optJSONObject("team") != null ? t.getJSONObject("team").optInt("id") : 0;
        ps.teamName      = t.optJSONObject("team") != null ? t.getJSONObject("team").optString("name","") : "";
        ps.teamAbbrev    = t.optJSONObject("team") != null ? t.getJSONObject("team").optString("abbreviation","") : "";
        ps.wins          = t.optInt("wins", 0);
        ps.losses        = t.optInt("losses", 0);
        ps.gb            = t.optString("wildCardGamesBack", t.optString("gamesBack", "-"));
        ps.isDivLeader   = t.optBoolean("divisionLeader", false);
        ps.divisionName  = division != null ? division.optString("nameShort", "") : "";
        ps.magicNumber     = t.optString("magicNumber", "-");
        ps.eliminationNumber = t.optString("eliminationNumber", "-");
        String clinch = t.optString("clinchIndicator", "");
        ps.clinchIndicator = clinch;
        return ps;
    }
}