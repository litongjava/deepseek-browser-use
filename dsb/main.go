package main

import (
	"fmt"
	"os"
	"path/filepath"
	"strings"
)

func dispatch(c *Client, a *Args, out *Printer) (int,error) {
	switch a.Command {
	case "script": return cmdScript(c,a,out)
	case "start":
		if a.AdbSerial != nil { return startAndroid(c,a,out) }
		return cmdStart(c,a,out)
	case "close": return cmdClose(c,a,out)
	case "health": return cmdHealth(c,a,out)
	case "upload": return cmdUpload(c,a,out)
	case "diagnose": return cmdControl(c,a,out)
	case "last": return cmdLast(c,a,out)
	case "history": return cmdHistory(c,a,out)
	case "report": return cmdReport(c,a,out)
	default: return ExitUsage,usageErrorf("unknown command")
	}
}

// Only a complete global option can precede root help without a command.
func globalHelpOption(token string) bool {
	name, value, inline := strings.Cut(token, "=")
	spec, err := newSpecIndex(commonSpecs()).lookup(name)
	if err != nil || spec == nil || spec.takesValue != inline {
		return false
	}
	if !inline {
		return true
	}
	return value != "" && assignOptions(&Args{}, map[string]any{spec.dest: value}, nil, nil) == nil
}

func run(argv []string) int {
	if len(argv)==0 {fmt.Print(helpText(""));return ExitOK}
	if argv[0]=="--version" || argv[0]=="version" {fmt.Println("dsb "+versionText());return ExitOK}
	if argv[0]=="help" || argv[0]=="--help" || argv[0]=="-h" || (len(argv)==2 && (argv[1]=="--help" || argv[1]=="-h")) {
		topic := ""
		if argv[0] == "help" && len(argv) > 1 {
			topic = argv[1]
		} else if len(argv) == 2 && !globalHelpOption(argv[0]) {
			topic = argv[0]
		}
		if topic != "" && !publicCommand(topic) { fmt.Fprintln(os.Stderr,"Unknown help topic"); return ExitUsage }
		fmt.Print(helpText(topic)); return ExitOK
	}
	a,err:=parseArgs(argv)
	if err!=nil {
		switch signal := err.(type) {
		case *helpRequested:
			if signal.Command!="" && !publicCommand(signal.Command) { fmt.Fprintln(os.Stderr,"Unknown help topic"); return ExitUsage }
			fmt.Print(helpText(signal.Command)); return ExitOK
		case *versionRequested:
			fmt.Println("dsb "+versionText()); return ExitOK
		}
		return report(0,err)
	}
	out:=NewPrinter(a)
	if a.Command=="server" {return report(cmdServer(a,out))}
	if !publicCommand(a.Command) {return report(migrationHint(a,out))}
	c,err:=buildClient(a);if err!=nil{return report(0,err)};code,err:=dispatch(c,a,out);return report(code,err,out)
}

func report(code int, err error, printers ...*Printer) int {
	if err == nil {
		if len(printers)>0 && printers[0]!=nil && printers[0].SelectMissed && code==ExitOK { return ExitUsage }
		return code
	}
	if len(printers) > 0 && printers[0] != nil {
		printers[0].Warn("错误: " + err.Error())
	} else {
		fmt.Fprintln(os.Stderr, "错误: " + err.Error())
	}
	if _, ok := asUsage(err); ok { return ExitUsage }
	return ExitTransport
}

func main(){argv:=os.Args[1:];name:=strings.TrimSuffix(strings.ToLower(filepath.Base(os.Args[0])),".exe");if name=="dsb-server"&&(len(argv)==0||argv[0]!="server"){argv=append([]string{"server"},argv...)};os.Exit(run(argv))}
