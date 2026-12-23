import pytest

from freshet_pond.workbook import write


@pytest.fixture(scope="session")
def workbook(tmp_path_factory):
    """The default workbook, exactly as the command line writes it."""
    path = tmp_path_factory.mktemp("workbook") / "pond.xlsx"
    assert write(path)["status"] == "success"
    return path
