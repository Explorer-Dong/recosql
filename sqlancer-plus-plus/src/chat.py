import argparse
import os
import random
import sys
from collections import defaultdict

# WebBaseLoader uses this value for outbound HTTP requests. Respect an explicit caller value while providing a
# descriptive default for local ShQveL runs.
os.environ.setdefault("USER_AGENT", "SQLancerPlusPlus-ShQveL/1.0 (+https://github.com/suyZhong/SQLancerPlusPlus)")

import yaml

from langchain_community.document_loaders import WebBaseLoader

DBMS_MAPPING = defaultdict(lambda: "Unknown", {
    "duckdb" : "DuckDB",
    "crate" : "CrateDB",
    "cratedb" : "CrateDB",
    "postgresql" : "PostgreSQL",
    "postgres" : "PostgreSQL",
    "cedardb" : "CedarDB",
    "cockroachdb" : "CockroachDB",
    "sqlite" : "SQLite",
    "tidb" : "TiDB",
    "monetdb" : "MonetDB",
})

DIR = os.path.dirname(os.path.abspath(__file__))
CONFIG_DIR = os.path.join(DIR, "..", "dbconfigs")
YAML_DIR = CONFIG_DIR + "/url.yml"


def get_docs_by_URL(url: str):
    loader = WebBaseLoader(url)
    # Bound documentation fetches: a stalled page must fail fast instead of
    # freezing the Java-side learning wait (observed >10min hangs on CockroachDB).
    loader.requests_timeout = int(os.getenv("SHQVEL_DOC_TIMEOUT_SECONDS", "120"))
    return loader.load()

def configure_google_search() -> bool:
    credentials = {
        "GOOGLE_API_KEY": "GOOGLE_API.txt",
        "GOOGLE_CSE_ID": "GOOGLE_CSE.txt",
    }
    for environment_variable, file_name in credentials.items():
        if os.getenv(environment_variable):
            continue
        credential_file = os.path.join(CONFIG_DIR, file_name)
        if os.path.isfile(credential_file):
            with open(credential_file) as credential:
                os.environ[environment_variable] = credential.read().strip()
    return all(os.getenv(environment_variable) for environment_variable in credentials)

def search_google_get_first_link(query: str):
    if not configure_google_search():
        raise RuntimeError(
            "No documentation URL is configured and Google search credentials are unavailable. "
            "Add an official documentation URL to dbconfigs/url.yml, or set GOOGLE_API_KEY and GOOGLE_CSE_ID."
        )

    from langchain_google_community import GoogleSearchAPIWrapper

    search = GoogleSearchAPIWrapper()
    print(f"Search result for {query}:", file=sys.stderr)
    result = search.results(query, 5)
    return result[0]["link"]

def get_urls_from_yaml(dbms: str, feature: str, dir: str, topic: str = "") -> list:
    with open(dir) as f:
        url_yaml = yaml.safe_load(f) or {}

    updated = False
    # get the dict to the level of feature
    try:
        feature_dict = url_yaml[dbms][feature]
    except (KeyError, TypeError):
        url = search_google_get_first_link(f"{dbms} {feature} documentation")
        print(f"Automatically found the URL for {dbms} {feature} documentation: {url}", file=sys.stderr)
        url_yaml.setdefault(dbms, {})[feature] = {"overview": [url]}
        feature_dict = url_yaml[dbms][feature]
        updated = True

    # get the fine-grained urls
    urls = []
    if topic == "" or topic == "overview":
        try:
            urls = feature_dict["overview"]
        except KeyError:
            raise ValueError(f"Please provide a valid feature. Available options are: {list(feature_dict.keys())}")
    else:
        try:
            urls = feature_dict[topic]
        except KeyError:
            if configure_google_search():
                url = search_google_get_first_link(f"{dbms} documentation for {topic}")
                print(f"Automatically found the URL for {dbms} documentation for {feature} {topic}: {url}",
                      file=sys.stderr)
                url_yaml[dbms][feature][topic] = [url]
                urls = [url]
                updated = True
            elif feature_dict.get("overview"):
                urls = feature_dict["overview"]
                print(
                    f"No URL configured for {dbms} {feature} {topic}; using the feature overview.",
                    file=sys.stderr,
                )
            else:
                raise RuntimeError(
                    f"No documentation URL configured for {dbms} {feature} {topic}. "
                    "Add one to dbconfigs/url.yml."
                )

    # update the yaml file
    if updated:
        with open(dir, "w") as f:
            yaml.dump(url_yaml, f)
    return urls


if __name__ == "__main__":
    argparser = argparse.ArgumentParser()
    argparser.add_argument("--dbms", type=str, default="")
    argparser.add_argument("--feature", type=str, default="",
                           choices=["datatype", "function", "command", "clause", "operator"])
    argparser.add_argument("--topic", type=str, default="")
    argparser.add_argument("--context-only", action="store_true", required=True,
                           help="Fetch documentation text for an offline Codex task; never call a model.")
    argparser.add_argument("--debug", action="store_true")
    argparser.add_argument("--yaml", type=str, default="")
    args = argparser.parse_args()

    avail_dbms = list(DBMS_MAPPING.keys())
    dbms = DBMS_MAPPING[args.dbms.lower()]
    if dbms == "Unknown":
        raise ValueError(f"Please provide an existing DBMS name. Available options are: {avail_dbms}")

    if args.yaml != "":
        yaml_dir = CONFIG_DIR + "/" + args.yaml
    else:
        yaml_dir = YAML_DIR

    urls = get_urls_from_yaml(dbms, args.feature, yaml_dir, args.topic)
    url = random.choice(urls)
    docs = get_docs_by_URL(url)
    context = "\n\n".join(doc.page_content for doc in docs)
    if args.debug:
        print(f"Fetched documentation from {url}", file=sys.stderr)
    print(context)
