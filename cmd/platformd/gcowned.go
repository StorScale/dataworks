package main

import (
	"net/http"
	"sort"
	"strings"
)

// Nessie's GC (the chart's nessie-gc CronJob) deletes the files no branch or
// tag needs from each table's folders. Adopted tables are registered in the
// platform's Nessie too, but their files are the other platform's: the GC
// leaves every table outside the platform's warehouse alone, except those
// taken over, which are the project's own where their files are, and asks
// here which those are, and in which folders.

// gcTakenOver is a table taken over: <namespace>.<table>, and its folders in
// its store (its location, and those its properties write data or metadata
// to instead), which the GC cleans with the store's key.
type gcTakenOver struct {
	Table   string   `json:"table"`
	Folders []string `json:"folders"`
}

// catalogAccount is who Nessie's GC is: the catalog's service account, the
// only one Nessie answers.
func catalogAccount() string {
	return "service-account-" + envOr("CATALOG_CLIENT_ID", "lakehouse-catalog")
}

// handleGCTakenOver is every project's tables taken over, with their folders,
// for Nessie's GC (the catalog's service account, by its Keycloak token). A
// table whose folders can't be read is left out and named under errors: the
// GC then leaves it alone too, as it does every table it isn't told of.
func (s *server) handleGCTakenOver(w http.ResponseWriter, r *http.Request) {
	who, err := s.bearer(r)
	if err != nil {
		s.fail(w, r, http.StatusUnauthorized, err.Error())
		return
	}
	if who != catalogAccount() {
		s.fail(w, r, http.StatusForbidden, "Nessie's GC's own: the catalog's service account's")
		return
	}
	out, errs := []gcTakenOver{}, []string{}
	if s.store == nil || s.history == nil {
		writeJSON(w, http.StatusOK, map[string]any{"tables": out, "errors": errs})
		return
	}
	specs, err := s.store.Projects(r.Context())
	if err != nil {
		s.fail(w, r, http.StatusBadGateway, err.Error())
		return
	}
	for _, p := range specs {
		if p == nil || p.Spec.Tables == nil {
			continue
		}
		t := p.Spec.Tables
		if firstOf(t.Catalog, "iceberg") != "iceberg" {
			continue // the platform's Nessie is the iceberg catalog
		}
		namespace := firstOf(t.Namespace, strings.ReplaceAll(p.Metadata.Name, "-", "_"))
		for _, ad := range t.Adopt {
			if ad.TakenOver.IsZero() {
				continue // still the other platform's: the GC leaves it alone
			}
			folders, err := s.history.iceberg.Folders(r.Context(), namespace, ad.Table)
			if err != nil {
				errs = append(errs, namespace+"."+ad.Table+": "+err.Error())
				continue
			}
			out = append(out, gcTakenOver{Table: namespace + "." + ad.Table, Folders: folders})
		}
	}
	sort.Slice(out, func(i, j int) bool { return out[i].Table < out[j].Table })
	writeJSON(w, http.StatusOK, map[string]any{"tables": out, "errors": errs})
}
