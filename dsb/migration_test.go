package main

import (
	"strings"
	"testing"
)

func TestRemovedInvocationsTranslateWithoutClient(t *testing.T) {
	for _, tc := range []struct{ argv []string; want string }{
		{[]string{"run","click_element_by_index","-p","index=12"}, `dsb -e 'await browserUse.click_element_by_index({index:12})'`},
		{[]string{"run","go_to_url","-p","url=X"}, `dsb -e 'await page.goto("X")'`},
		{[]string{"methods"}, `dsb -e 'return browserUse.methods()'`},
		{[]string{"targets","--adb","serial","--package","pkg","--id","98"}, `dsb start --adb 'serial' --package 'pkg' --list-targets --id '98'`},
	} {
		a, err := parseArgs(tc.argv); if err != nil {t.Fatal(err)}
		var text strings.Builder; out := NewPrinter(a); out.Out,out.ErrOut=&text,&text
		code,err := migrationHint(a,out)
		if err!=nil || code!=ExitUsage || text.String()!=tc.want+"\n" {t.Errorf("%v: %d %v %q",tc.argv,code,err,text.String())}
	}
}

func TestHelpOmitsRemovedCommands(t *testing.T) {
	for _, name := range []string{"run","batch","js","state","list_methods"} {
		if strings.Contains(helpText(""),"dsb "+name) || helpText(name)!="Unknown help topic\n" {t.Fatal(name)}
	}
}
