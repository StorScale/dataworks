package main

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"reflect"
	"testing"

	"github.com/StorScale/dataworks/internal/catalog"
	"github.com/StorScale/dataworks/internal/project"
)

// Nessie's GC is told the tables taken over, with their folders, and only
// those: an adopted table still the other platform's isn't among them, so
// the GC never touches its files.
func TestTheGCIsToldOnlyTheTablesTakenOver(t *testing.T) {
	nessie := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/iceberg/v1/config":
			w.Write([]byte(`{"defaults": {"prefix": "main%7Cwarehouse"}}`))
		case "/iceberg/v1/main|warehouse/namespaces/data_navigator/tables/t_owned":
			w.Write([]byte(`{"metadata-location": "s3a://data-acquisition/warehouse/aiq/t_owned/metadata/00009-a.metadata.json",
				"metadata": {"location": "s3a://data-acquisition/warehouse/aiq/t_owned",
				"properties": {"write.data.path": "s3a://data-acquisition/warehouse/aiq/t_owned/data/"}}}`))
		case "/iceberg/v1/main|warehouse/namespaces/data_navigator/tables/t_gone":
			http.NotFound(w, r)
		default:
			t.Errorf("unexpected %s", r.URL.Path)
			http.NotFound(w, r)
		}
	}))
	defer nessie.Close()
	parse := func(js string) *project.Project {
		p, err := project.Parse([]byte(js))
		if err != nil {
			t.Fatal(err)
		}
		return p
	}
	st := &projectsKept{specs: map[string]*project.Project{
		"data-navigator": parse(`{"apiVersion":"platform.storscale.io/v1alpha1","kind":"Project","metadata":{"name":"data-navigator"},
			"spec":{"members":[{"group":"engineers","role":"editor"}],"tables":{"adopt":[
				{"table":"t_adopted","from":"lakehouse.compliance.t_adopted"},
				{"table":"t_owned","from":"lakehouse.compliance.t_owned","takenOver":"2026-11-20T10:00:00Z","takenOverBy":"bob"},
				{"table":"t_gone","from":"lakehouse.compliance.t_gone","takenOver":"2026-11-21T10:00:00Z","takenOverBy":"bob"}]}}}`),
		"crm": parse(`{"apiVersion":"platform.storscale.io/v1alpha1","kind":"Project","metadata":{"name":"crm"},
			"spec":{"members":[{"group":"engineers","role":"editor"}],"tables":{}}}`),
	}}
	s := &server{store: st, tokenUser: func(raw string) (string, error) { return raw, nil },
		history: &history{iceberg: &catalog.Iceberg{HTTP: nessie.Client(), Base: nessie.URL + "/iceberg", Warehouse: "warehouse"}}}
	ask := func(token string) (int, map[string]json.RawMessage) {
		r := httptest.NewRequest("GET", "/internal/gc/taken-over", nil)
		r.Header.Set("Authorization", "Bearer "+token)
		w := httptest.NewRecorder()
		s.handleGCTakenOver(w, r)
		var body map[string]json.RawMessage
		json.Unmarshal(w.Body.Bytes(), &body)
		return w.Code, body
	}
	if code, _ := ask("bob"); code != http.StatusForbidden {
		t.Errorf("bob: HTTP %d, want 403: the GC's alone", code)
	}
	code, body := ask("service-account-lakehouse-catalog")
	if code != http.StatusOK {
		t.Fatalf("the GC: HTTP %d", code)
	}
	var tables []gcTakenOver
	var errs []string
	json.Unmarshal(body["tables"], &tables)
	json.Unmarshal(body["errors"], &errs)
	want := []gcTakenOver{{Table: "data_navigator.t_owned", Folders: []string{
		"s3a://data-acquisition/warehouse/aiq/t_owned", "s3a://data-acquisition/warehouse/aiq/t_owned/data"}}}
	if !reflect.DeepEqual(tables, want) {
		t.Errorf("tables %+v, want %+v (the adopted one isn't the GC's)", tables, want)
	}
	if len(errs) != 1 || errs[0] == "" {
		t.Errorf("errors %q: want the one whose folders can't be read, left out", errs)
	}
}
