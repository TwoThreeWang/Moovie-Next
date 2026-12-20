package db

import (
	"slices"
	"testing"
)

func TestSplitSQLStatements(t *testing.T) {
	sqlText := `-- comment with ; semicolon
/* block ; comment */
CREATE INDEX CONCURRENTLY IF NOT EXISTS a_idx ON media (year) WHERE note <> 'a;b';
INSERT INTO t (v) VALUES ('it''s;ok');
-- trailing comment only;
`
	got := splitSQLStatements(sqlText)
	want := []string{
		"-- comment with ; semicolon\n/* block ; comment */\nCREATE INDEX CONCURRENTLY IF NOT EXISTS a_idx ON media (year) WHERE note <> 'a;b'",
		"INSERT INTO t (v) VALUES ('it''s;ok')",
	}
	if !slices.Equal(got, want) {
		t.Fatalf("got %#v, want %#v", got, want)
	}
}

func TestSplitSQLStatementsDollarQuotes(t *testing.T) {
	sqlText := `DO $$ BEGIN PERFORM 'a;b'; PERFORM 1; END $$;
CREATE FUNCTION demo() RETURNS text LANGUAGE sql AS $body$ SELECT 'a;b'::text; $body$;
/* outer /* nested ; */ comment */ SELECT $1, "foo;bar", foo$tag$;
SELECT 2;`
	want := []string{
		`DO $$ BEGIN PERFORM 'a;b'; PERFORM 1; END $$`,
		`CREATE FUNCTION demo() RETURNS text LANGUAGE sql AS $body$ SELECT 'a;b'::text; $body$`,
		`/* outer /* nested ; */ comment */ SELECT $1, "foo;bar", foo$tag$`,
		`SELECT 2`,
	}
	if got := splitSQLStatements(sqlText); !slices.Equal(got, want) {
		t.Fatalf("got %#v, want %#v", got, want)
	}
}

func TestSplitSQLStatementsEscapeStrings(t *testing.T) {
	sqlText := `SELECT E'it\'s;ok', e'\\;still in string';
SELECT 'normal;string';`
	want := []string{`SELECT E'it\'s;ok', e'\\;still in string'`, `SELECT 'normal;string'`}
	if got := splitSQLStatements(sqlText); !slices.Equal(got, want) {
		t.Fatalf("got %#v, want %#v", got, want)
	}
}
