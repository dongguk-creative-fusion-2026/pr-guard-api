// prguard-cost-engine prices observed SQS usage with CloudCostTree's Go library.
package main

import (
	_ "embed"
	"encoding/json"
	"fmt"
	"math"
	"os"
	"path/filepath"
	"runtime/debug"
	"strconv"

	"github.com/rulssss/cloudcosttree/cli/pkg/cost"
	"github.com/rulssss/cloudcosttree/cli/pkg/model"
)

// Embedded SQS subset of CloudCostTree v0.2.50 data/prices.json. The five
// mandatory catalog maps retain a real entry each; only SQS is ever quoted.
//
//go:embed sqs-catalog.json
var snapshot []byte

type request struct {
	Region string                  `json:"region"`
	Base   int64                   `json:"base"`
	Head   int64                   `json:"head"`
	Tiers  []cost.DataTransferTier `json:"tiers"`
}

func quote(req request) (map[string]string, error) {
	var catalog cost.PriceCatalogFile
	if err := json.Unmarshal(snapshot, &catalog); err != nil {
		return nil, err
	}
	section, found := catalog.Regions[req.Region]
	if !found && len(req.Tiers) == 0 {
		return nil, fmt.Errorf("no SQS snapshot for %q", req.Region)
	}
	if !found {
		// The caller supplies the entire SQS price ladder. Reuse only the
		// required non-SQS schema fields for regions added after the snapshot.
		section = catalog.Regions[catalog.Metadata.Region]
	}
	if len(req.Tiers) > 0 {
		for i, t := range req.Tiers {
			if t.PricePerGB < 0 || t.UpToGB < 0 || (i == len(req.Tiers)-1) != (t.UpToGB == 0) ||
				(i > 0 && t.UpToGB != 0 && t.UpToGB <= req.Tiers[i-1].UpToGB) {
				return nil, fmt.Errorf("invalid SQS price tier %d", i)
			}
		}
		section.UsageBasedPerUnitRates = map[string]float64{"sqs": req.Tiers[0].PricePerGB}
		section.UsageRateTiers = map[string][]cost.DataTransferTier{"sqs": req.Tiers}
	}
	catalog.Regions = map[string]cost.RegionalPrices{req.Region: section}
	dir, err := os.MkdirTemp("", "prguard-prices-")
	if err != nil {
		return nil, err
	}
	defer os.RemoveAll(dir)
	path := filepath.Join(dir, "prices.json")
	if err := cost.WriteCatalogFile(path, catalog); err != nil {
		return nil, err
	}
	engine, err := cost.LoadPriceCatalogForRegion(path, req.Region)
	if err != nil {
		return nil, err
	}
	result := map[string]string{"engine": "CloudCostTree", "module": "github.com/rulssss/cloudcosttree/cli/pkg/cost"}
	info, ok := debug.ReadBuildInfo()
	if ok {
		for _, dep := range info.Deps {
			if dep.Path == "github.com/rulssss/cloudcosttree/cli" {
				result["engineVersion"] = dep.Version
			}
		}
	}
	if len(req.Tiers) == 0 {
		result["publicationDate"] = catalog.Metadata.LastUpdated
		result["catalogUrl"] = "https://github.com/rulssss/cloudcosttree/blob/v0.2.50/data/prices.json"
	}
	for label, units := range map[string]int64{"monthlyBaseUSD": req.Base, "monthlyHeadUSD": req.Head} {
		if units < 0 || units > 1<<53-1 {
			return nil, fmt.Errorf("request units outside exact supported range")
		}
		amount, priced := engine.UsageBasedMonthly(model.Resource{
			Type: "sqs", MonthlyUsageQuantity: float64(units), DeclaredZeroUsage: units == 0,
		})
		if !priced || math.IsInf(amount, 0) || math.IsNaN(amount) {
			return nil, fmt.Errorf("CloudCostTree could not price SQS units")
		}
		result[label] = strconv.FormatFloat(amount, 'g', 15, 64)
	}
	return result, nil
}

func main() {
	var req request
	err := json.NewDecoder(os.Stdin).Decode(&req)
	if err == nil {
		var result map[string]string
		result, err = quote(req)
		if err == nil {
			err = json.NewEncoder(os.Stdout).Encode(result)
		}
	}
	if err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}
