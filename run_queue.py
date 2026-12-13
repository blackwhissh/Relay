"""Windows-friendly way to start a finite local batch."""

import sys
from pathlib import Path
import board
import worker


def main():
    choices = []
    for project in board.read()["projects"]:
        queued = [t for t in project["tickets"] if t["job"] == "queued"]
        if not queued or project["sample"]:
            continue
        choices.append((project, queued))
        print(
            f"{len(choices)}. {project['name']} ({project['key']})  {project['repo'] or 'No linked repository'}"
        )
        for t in queued:
            print("  ", t["id"], t["title"])
    if not choices:
        print("No real tickets queued. Open Relay and select tickets first.")
        return
    number = int(input("Project number: "))
    if not 1 <= number <= len(choices):
        raise ValueError("Choose a listed project.")
    project, queued = choices[number - 1]
    repo = Path(
        input("Full path to your trusted, clean local Git checkout: ")
        .strip()
        .strip('"')
    ).resolve()
    worker.validate(project, repo)
    worker.executable()
    amount = int(input(f"Maximum number of jobs to run (1–{len(queued)}): "))
    if not 1 <= amount <= len(queued):
        raise ValueError("Choose a positive count within the current queue.")
    print(
        "Each job may use two Codex sessions, run repository code and consume your allowance."
    )
    print(
        "Results stay in data/runs for review. Only continue with trusted code and tickets."
    )
    if input("Type RUN to start: ") != "RUN":
        return
    sys.argv = ["worker.py", project["key"], str(repo), "--limit", str(amount)]
    worker.main()


if __name__ == "__main__":
    try:
        main()
    except (ValueError, RuntimeError) as error:
        print(error)
