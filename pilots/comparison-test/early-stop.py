"""What the early stop of main.SequentialDifferenceTest (settings that look alike, from game 20) costs and saves:
detection without and with it, and mean games per setting, for the mix test and the head-to-head test.

Usage: python pilots/comparison-test/early-stop.py   (~15 s)
"""
import simulation as sim
from simulation import np

RUNS = 40000
ALIKE_FROM_GAMES = 20                              # as in SequentialDifferenceTest
MIX = dict(critical=7.2, alike=1.0)
HEAD_TO_HEAD = dict(critical=5.2, alike=0.5)


def summary(statistic, critical, alike):
    looks = sim.looks()
    reached = statistic >= critical - sim.TOLERANCE
    stopped = (looks >= ALIKE_FROM_GAMES) & (statistic <= alike * looks / sim.MAX_GAMES + sim.TOLERANCE)
    last = len(looks) - 1
    first = lambda hits: np.where(hits.any(axis=1), hits.argmax(axis=1), last + 1)
    different, alike_look = first(reached), first(stopped)
    detected = different <= np.minimum(alike_look, last)
    games = lambda look: looks[np.minimum(look, last)].mean()
    return (f"detected {100 * reached.any(axis=1).mean():.1f}% -> {100 * detected.mean():.1f}%, "
            f"games {games(different):.0f} -> {games(np.minimum(different, alike_look)):.0f}")


def main():
    rng = np.random.default_rng(21)
    print("scores against the shared opponent when starting gives nothing; without -> with the early stop")
    for a, b in ((.5, .5), (.9, .5), (.8, .5), (.8, .2)):
        for draw in (0, .6):
            for advantage in (0, 1):
                results = [sim.results(rng, RUNS, sim.logit(score), draw, advantage) for score in (a, b)]
                print(f"  {a} v {b}, draws {draw}, first-player advantage {advantage}: {summary(sim.stratified(*results), **MIX)}")
    print("head to head")
    for score in (.5, .65, .75):
        for advantage in (0, 1):
            results = sim.results(rng, RUNS, sim.logit(score), 0, advantage)
            print(f"  score {score}, first-player advantage {advantage}: {summary(sim.head_to_head(*results), **HEAD_TO_HEAD)}")


if __name__ == "__main__":
    main()
