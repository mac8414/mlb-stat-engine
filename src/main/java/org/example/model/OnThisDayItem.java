package org.example.model;

public class OnThisDayItem {
    public int    year;
    public String description;   // "World Series Game 6", "NLCS Game 3", "Regular Season", etc.
    public String awayTeam;
    public String homeTeam;
    public int    awayTeamId;
    public int    homeTeamId;
    public int    awayScore;
    public int    homeScore;
    public String gameType;      // W, F, L, D, C, R
    public boolean isPostseason;
    public int    seriesGameNumber;
    public int    gamesInSeries;
}
