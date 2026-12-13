"""What the early stop of main.SequentialDifferenceTest (settings that look alike, from game 20) costs and saves:
detection without and with it, and mean games per setting, for the mix test and the head-to-head test.

Usage: python pilots/comparison-test/early-stop.py   (~10 s)
"""
import simulation as sim
from simulation import np

RUNS = 60000
ALIKE_FROM_GAMES = 20                              # as in SequentialDifferenceTest
MIX = dict(critical=7.4, alike=1.0)
HEAD_TO_HEAD = dict(critical=5.2, alike=0.5)


def summary(statistic, critical, alike):
    reached = statistic >= critical - 1e-4
    stopped = (sim.LOOKS >= ALIKE_FROM_GAMES) & (statistic <= alike * sim.LOOKS / sim.GAMES + 1e-4)
    last = len(sim.LOOKS) - 1
    first = lambda looks: np.where(looks.any(axis=1), looks.argmax(axis=1), last + 1)
    different, alike_look = first(reached), first(stopped)
    detected = different <= np.minimum(alike_look, last)
    games = lambda look: sim.LOOKS[np.minimum(look, last)].mean()
    return (f"detected {100 * reached.any(axis=1).mean():.1f}% -> {100 * detected.mean():.1f}%, "
            f"games {games(different):.0f} -> {games(np.minimum(different, alike_look)):.0f}")


def main():
    rng = np.random.default_rng(21)
    counts = lambda mix: sim.counts(sim.scores(rng, RUNS, mix))
    print("win/draw/loss mixes against the shared opponent, without -> with the early stop")
    for a, b in (((.5, 0, .5), (.5, 0, .5)), ((.25, .5, .25), (.25, .5, .25)), ((.9, 0, .1), (.5, 0, .5)),
                 ((.8, 0, .2), (.5, 0, .5)), ((.6, .3, .1), (.3, .4, .3)), ((.3, .7, 0), (.02, .98, 0))):
        print(f"  {a} vs {b}: {summary(sim.mix_statistic(counts(a), counts(b)), **MIX)}")
    print("head to head")
    for mix in ((.5, 0, .5), (.2, .6, .2), (.65, 0, .35), (.75, 0, .25), (.3, .6, .1)):
        print(f"  {mix}: {summary(sim.head_to_head_statistic(counts(mix)), **HEAD_TO_HEAD)}")


if __name__ == "__main__":
    main()
