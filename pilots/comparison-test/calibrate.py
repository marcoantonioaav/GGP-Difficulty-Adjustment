"""Critical values of main.SequentialDifferenceTest: at most 5% false positives over all looks of a comparison,
for every draw rate, win rate and first-move advantage tried, and what the mix test detects at that value.

Usage: python pilots/comparison-test/calibrate.py   (~20 s)
"""
import simulation as sim
from simulation import np

CRITICAL_MIX, CRITICAL_HEAD_TO_HEAD = 7.4, 5.2   # as in SequentialDifferenceTest
BATCH = 20000


def rate(statistic, critical, batches=10):
    """Percent of runs whose statistic reaches the critical value at any look."""
    return 100 * np.mean([(statistic() >= critical - 1e-4).any(axis=1).mean() for _ in range(batches)])


def mix_null(rng, mix, seat):
    return lambda: sim.mix_statistic(sim.counts(sim.scores(rng, BATCH, mix, seat)), sim.counts(sim.scores(rng, BATCH, mix, seat)))


def hardest_nulls(rng, keep=5):
    draws = (0, .02, .05, .1, .2, .35, .5, .65, .8, .9, .95, .98)
    nulls = []
    for draw in draws:
        for share in (.5, .7, .85, .95, 1):
            win = round((1 - draw) * share, 3)
            mix = (win, draw, round(1 - win - draw, 3))
            for seat in (0, .6) if mix[2] > 0 else (0,):
                nulls.append((np.quantile(mix_null(rng, mix, seat)().max(axis=1), .95), mix, seat))
    return sorted(nulls, reverse=True)[:keep]


def main():
    rng = np.random.default_rng(11)
    print(f"false positives, win/draw/loss mix, critical value {CRITICAL_MIX}:")
    for _, mix, seat in hardest_nulls(rng):
        print(f"  win/draw/loss {mix}, seat {seat}: {rate(mix_null(rng, mix, seat), CRITICAL_MIX):.2f}%")
    print(f"false positives, head to head, critical value {CRITICAL_HEAD_TO_HEAD}:")
    for draw in (0, .02, .1, .2, .5):
        mix = ((1 - draw) / 2, draw, (1 - draw) / 2)
        statistic = lambda: sim.head_to_head_statistic(sim.counts(sim.scores(rng, BATCH, mix)))
        print(f"  draws {draw}: {rate(statistic, CRITICAL_HEAD_TO_HEAD):.2f}%")
    print("detected by the mix test (win/draw/loss against the shared opponent):")
    for a, b in (((.9, .05, .05), (.05, .9, .05)), ((.3, .7, 0), (.02, .98, 0)), ((.9, 0, .1), (.5, 0, .5)),
                 ((.9, 0, .1), (.7, 0, .3)), ((.5, 0, .5), (.02, .96, .02))):
        statistic = sim.mix_statistic(sim.counts(sim.scores(rng, BATCH, a)), sim.counts(sim.scores(rng, BATCH, b)))
        found = statistic >= CRITICAL_MIX - 1e-4
        games = np.where(found.any(axis=1), sim.LOOKS[found.argmax(axis=1)], sim.GAMES)
        print(f"  {a} vs {b}: {100 * found.any(axis=1).mean():.0f}%, {games.mean():.0f} games per setting")


if __name__ == "__main__":
    main()
