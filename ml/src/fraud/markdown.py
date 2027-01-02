"""The little Markdown the published pages share."""


def usd(cents: float) -> str:
    return f"${cents / 100:,.0f}"


def count(value: float) -> str:
    return f"{value:,.0f}"


def table(header: list[str], rows: list[list[str]]) -> str:
    lines = [header, ["---"] * len(header), *rows]
    return "\n".join("| " + " | ".join(line) + " |" for line in lines)
