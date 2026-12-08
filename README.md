# PitchQuant

Quantitative football valuation for the Premier League 2025/26: estimate player market values with a regression model and flag players whose reported value is far from the estimate.

This is a personal learning project (beginner Java, first-year student). It is **not** investment or transfer advice.

## What it does
- Builds a player table (age, position, minutes, goals, assists, market value) for every Premier League player of one season.
- Baseline: median value by position and age group (leave-one-out).
- Regression: `ln(value)` on age, age squared, goals/90, assists/90, minutes and position, fitted with ordinary least squares (normal equations, Gauss-Jordan elimination, written from scratch).
- Honest evaluation: 5-fold cross-validation, so every player is predicted by a model that never saw him. On the practice data the median error was about EUR 7m for the regression and EUR 9m for the baseline.
- Local website: search, filters, sorting, player pages with similar players, a chart of reported value against model estimate, and a squad builder (budget level or custom budget, formation) with a simple risk section.

## Limits (please read)
- One season only, random folds. This is not a forecast of future values.
- The model does not know club, fame, contract, injuries or playing style. A gap is a question to investigate, not proof of a mispriced player.
- Market values are Transfermarkt estimates, not transfer fees or salaries.

## Data and rights
- **No real data is included in this repository** (`data/` is git-ignored). The project was built with data derived from Transfermarkt through the Kaggle / GitHub dataset `dcaribou/transfermarkt-datasets` (the compilation is published as CC0). The market values and match records are originally Transfermarkt's. Read the Transfermarkt terms of use before redistributing or publishing anything built from it.
- To run the code with real data, download `appearances.csv`, `player_valuations.csv` and `players.csv` from that dataset into `data/raw/` yourself.
- To try the project without any real data, use the **synthetic** sample in `sample/` (see `sample/README.txt`). Its players and clubs are invented; results from it mean nothing about football.
- PitchQuant is an independent study project. It is not affiliated with, endorsed by or connected to the Premier League or any football club. Club badges in the website are original placeholders (one shield shape, club colours, three letters), not the clubs' crests. No league or club logos are included.

## Run (Java 21 or newer)
```
java BuildCsv.java      # builds data/players_2025-26.csv (needs the real raw files, see above)
java Model.java         # fits the model, writes data/model_2025-26.csv
java Squad.java rich 4-3-3   # optional terminal squad builder (rich, mid, low or a number in EUR m)
java Server.java        # open http://localhost:8080
```

## Files
- `BuildCsv.java`: raw files to one player table
- `Model.java`: regression, cross-validation, results in the terminal
- `Squad.java`: squad optimiser and risk in the terminal
- `Server.java`: website (JDK built-in HTTP server, no libraries)

## Roadmap
Model improvements with chronological backtesting, season selector.
