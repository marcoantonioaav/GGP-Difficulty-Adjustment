"""False positives of the v7 comparison, which v8 replaced: Welch's t-test of the head-to-head scores against each
setting's own 50 self-play games, at p < 0.05 for either setting, after every 2 games.

Usage: python pilots/comparison-test/v7-test-error-rate.py   (~10 s; needs scipy)
"""
import simulation as sim
from simulation import np
from scipy import stats

RUNS = 20000
GAMES = 50
LOOKS = sim.looks(GAMES)


def scores(rng, mix):
    """Scores (1, 0.5, 0) of RUNS series of GAMES games; mix = (win, draw, loss)."""
    roll = rng.random((RUNS, GAMES))
    return np.where(roll < mix[0], 1.0, np.where(roll < mix[0] + mix[1], 0.5, 0.0))


def welch_p(base, mean, variance):
    """p at every look; as v7 did, a look before the last is skipped when either sample has no variance."""
    base_mean, base_variance = base.mean(axis=1)[:, None], base.var(axis=1, ddof=1)[:, None]
    a, b = base_variance / GAMES, variance / LOOKS
    with np.errstate(all="ignore"):
        freedom = (a + b) ** 2 / (a * a / (GAMES - 1) + b * b / (LOOKS - 1))
        p = 2 * stats.t.sf(np.abs((base_mean - mean) / np.sqrt(a + b)), freedom)
    skipped = (base_variance < 1e-12) | (variance < 1e-12)
    skipped[:, -1] = False
    return np.where(skipped | np.isnan(p), 1.0, p)


def main():
    rng = np.random.default_rng(1)
    for draw in (0, .5, .9, .96):
        mix = ((1 - draw) / 2, draw, (1 - draw) / 2)
        cross = scores(rng, mix)
        total, squares = np.cumsum(cross, axis=1)[:, 1::2], np.cumsum(cross ** 2, axis=1)[:, 1::2]
        mean = total / LOOKS
        variance = np.maximum(0, (squares - total ** 2 / LOOKS) / (LOOKS - 1))
        p = np.minimum(welch_p(scores(rng, mix), mean, variance),
                       welch_p(scores(rng, mix), 1 - mean, variance))
        print(f"equal settings, {100 * draw:.0f}% draws: declared different {100 * (p < .05).any(axis=1).mean():.1f}%")


if __name__ == "__main__":
    main()
