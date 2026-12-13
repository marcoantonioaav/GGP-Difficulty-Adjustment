# The difficulty search (v8)

How the experiment decides which settings of an agent play differently. Current since 2026-12-13.
How a single game is played (thinking time, quiet cores, draw rules) did not change from v7: see
[cpu-budget-and-quiet-cores.md](cpu-budget-and-quiet-cores.md) and
[step-caps-and-draw-rules.md](step-caps-and-draw-rules.md). References: [SOURCES.md](../SOURCES.md).

## Settings

A setting is a Beta(alpha, beta) with alpha + beta = 1000. For each move the agent draws a target
value in [0, 1] and plays the move whose value is closest. 984.375/15.625 ("984/16") plays to win,
500/500 aims for a draw, and 15.625/984.375 ("16/984") plays to lose.

## Comparing two settings

**Through a shared opponent.** The two settings never play each other. Each plays the setting halfway
between them, and their win/draw/loss mixes against it are compared. Head to head, a perfect player
and a perfect drawer would only draw, and look equal.

| Compared | Shared opponent |
|---|---|
| 984/16 and 500/500 | 750/250 |
| 16/984 and 500/500 | 250/750 |
| 984/16 and 750/250 | 875/125 |
| 750/250 and 500/500 | 625/375 |

The extremes count as 1000 and 0 when halving. **No setting ever plays itself.**

**The mix, not the average score.** A setting that always draws and one that wins half and loses half
both score 0.5, but they play differently, so the whole win/draw/loss mix is compared.

**Within each starting side.** In many games the side that starts has an advantage. Each setting starts half
of its games, so the advantage favours neither, but it adds noise. The results are therefore compared
separately in the games the settings started and in those they did not, and the two comparisons are combined:
the generalized Cochran-Mantel-Haenszel test (general association) on two 2 x 3 tables, one per starting
side. Compared with one pooled table per setting, at the same 40 games (`pilots/comparison-test/stratification.py`;
settings that score 90% and 50% against the opponent, no draws):

| First player's score between equals | Pooled, detected | Stratified, detected |
|---|---|---|
| 50% | 94% | 94% |
| 73% | 86% | 91% |
| 88% | 43% | 76% |
| 98% | 0% | 3% |

Adding up a separate chi-squared per side, without combining the differences first, detects less than the
stratified test in every case tried.

**Sequentially.** Each setting plays up to 40 games, 20 from each side. After every 2 games per setting the
test looks, and stops at the first significant difference. The threshold is strict at first and loosens as
games accumulate (Wang-Tsiatis boundary, Delta = 0.25, between the Pocock and O'Brien-Fleming boundaries):
the statistic times sqrt(n / 40) must reach 7.2.

The constant comes from simulation (`pilots/comparison-test/calibrate.py`): at most 4.9% false positives per
comparison over all 20 looks in the hardest of 200 combinations of strength, draw rate and first-player
advantage. It holds only for 40 games and a look every 2.

**Stopping when the settings look alike.** From game 20 on, a comparison also stops as "not different" when
the weighted statistic is at most n / 40 (n / 80 head to head). In the literature this is a *non-binding
futility rule*: the critical values are set as if it did not exist, so it can only lower the false
positives, and what has to be checked is the power it costs. In simulation
(`pilots/comparison-test/early-stop.py`) that is about 1 point, and comparisons of equal settings take 25-30
games per setting instead of 40. The cut-offs are our own, chosen by simulation.

## The search

1. Compare 984/16 with 500/500, and 16/984 with 500/500.
2. If neither differs, 984/16 and 16/984 play each other: the only head-to-head comparison. If they are
   equal, the side that starts scores the same whichever of them it is. That is tested with Mantel's mean
   score statistic (win 1, draw 0, loss -1), with critical value 5.2. If they don't differ either, every
   setting is equivalent and one is reported.
3. Otherwise, try the setting halfway between each pair of neighbours that differ. It is kept if it
   differs from both, and the two new intervals are halved in the next round.

**Rounds.** The number of rounds (`Settings.splittingRounds`) is **1** for now: up to 5 settings per search.
Two rounds give up to 9. The plan is to finish every search with one round, report that, and add rounds if
there is time. Raising the number reopens the finished searches; they repeat the same decisions from the
recorded games and only play the new comparisons.

Every game is recorded once and reused by any later comparison that needs the same pairing.

## Code

| Class | Role |
|---|---|
| `ConfigurationSearch` | which settings to try |
| `SettingComparison` | whether two settings differ, through the shared opponent |
| `SequentialDifferenceTest` | the statistics and their critical values |
| `SettingScale`, `Pairing`, `OutcomeTally` | halfway settings, who plays whom, win/draw/loss counts |
| `ResumableDifficultySearch` | plays, checkpoints and resumes the games |

`tests.SharedOpponentSearchSelfTest` runs the whole search on simulated players.

## Cost

Games per search, from the real search code on simulated players (`pilots/comparison-test/SearchCost.java`,
300 searches per row). The players are a simple model, so this shows the range, not a forecast.

| Draws between equals | Score of 984/16 against 500/500 | 1 round: games, median (90th percentile) | 2 rounds | 5 rounds |
|---|---|---|---|---|
| none | 0.50 (all equal) | 120 (160) | 120 (160) | 120 (160) |
| none | 0.77 | 188 (256) | 188 (256) | 188 (256) |
| none | 0.92 | 264 (324) | 324 (480) | 324 (488) |
| none | 0.99 | 200 (236) | 572 (672) | 688 (940) |
| half | 0.50 (all equal) | 148 (188) | 148 (188) | 148 (188) |
| half | 0.77 | 260 (340) | 264 (440) | 264 (440) |
| half | 0.92 | 256 (296) | 552 (672) | 576 (796) |
| half | 0.99 | 160 (176) | 552 (620) | 1192 (1528) |

With one round, the hard cases are the middling ones: large differences are decided in a few games. With
more rounds, the more the settings differ, the more of them there are to find.

## What changed from v7, and why

- v7 compared head-to-head scores with each setting's 50 self-play games by Welch's t-test at p < 0.05
  after every 2 games. Looking that often made equal settings "differ" in 10-33% of comparisons,
  depending on the draw rate (`pilots/comparison-test/v7-test-error-rate.py`).
- v7's search tried a near-duplicate right after 750/250 and then gave up the interval, so it could not
  find anything between 500/500 and 750/250.

**Older games are not reused.** v7 has none in the shared-opponent pairings. v5 has them, but its thinking
time was wall-clock time under uneven load. For the same settings, its UCT agents searched 0.12-0.46
times as much per move as v7's (median 0.30) and its Minimax agents 0.77-1.24 times as deep (median
0.89). The search effort differed clearly in every one of the 13 searches checked, and 9 of 48 shared
pairings had a different outcome mix at p < 0.05, where about 2 are expected by chance.

## Limitations

- The 5% holds for each comparison, not for a whole search, which makes several.
- "Not different" means no difference was detected in at most 40 games against one opponent. It is not proof of
  equal strength, and another opponent might separate the two.
- In a game where the side that starts decides nearly every result, no test can tell settings apart from the
  outcomes. The v7 self-play scores of the first player ranged from 0.28 to 0.74, which is not that extreme.
- The stratified test combines the two sides, so it would miss a difference that favours one setting when it
  starts and the other when it does not.
- A setting is compared with its neighbours only. That non-neighbours differ is assumed.
