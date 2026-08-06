package org.example.model;

import java.util.List;

public class PlayerStatsResponse {
    // Set when disambiguation is needed
    public List<PlayerMatch> multipleMatches;

    // Set when stats are found
    public int playerId;
    public String fullName, position, team, season, asOf;
    public String careerBestAvg;
    public String careerBestAvgYear;
    public String careerBestEra;
    public String careerBestEraYear;
    public HittingStats hitting;
    public PitchingStats pitching;
    /** True when this player should be read as a pitcher (drives recent-form and streak stat group). */
    public boolean pitcherView;
    public RecentForm recentForm;
    public Streak streak;
    public String error;

    /**
     * Current hitting / scoreless-outing streak for the season in view.
     * For past seasons this holds that season's longest streak instead (current = false).
     */
    public static class Streak {
        /** HIT | HITLESS | SCORELESS | NONE */
        public String type;
        public int games;
        public String label;   // headline, e.g. "12-GAME HIT STREAK"
        public String detail;  // supporting line, e.g. "18-FOR-48 · 4 HR · SINCE JUL 22"
        public boolean current; // true = active streak, false = season-best (historical seasons)
    }

    public static class RecentForm {
        public SplitLine l7;
        public SplitLine l14;
        public SplitLine l30;
    }

    public static class SplitLine {
        public int games;
        // Hitting
        public String avg;
        public String ops;
        public String obp;
        public String slg;
        public int homeRuns;
        public int rbi;
        public int strikeOuts;
        // Pitching
        public String era;
        public String whip;
        public String inningsPitched;
        public int wins;
        public int losses;
    }
}
