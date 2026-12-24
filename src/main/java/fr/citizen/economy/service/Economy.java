package fr.citizen.economy.service;

import fr.citizen.economy.persistence.Database;

import java.util.function.Consumer;

/** Conteneur de tous les services metier, construit une seule fois autour d'une base ouverte. */
public final class Economy {
    public final Database db;
    public final PlayerManager players;
    public final CompanyManager companies;
    public final EmployeeManager employees;
    public final BankManager bank;
    public final TransactionManager transactions;
    public final PayrollManager payroll;
    public final TaxManager tax;
    public final TreasuryManager treasury;
    public final AnnouncementManager announcements;
    public final InvoiceManager invoices;
    public final NotificationManager notifications;
    public final AdminManager admin;
    public final CensusManager census;
    public final RoyalStaffManager staff;
    public final StockManager stock;
    public final RecipeManager recipes;
    public final ServiceManager services;
    public final SalesManager sales;
    public final BuybackManager buybacks;
    public final AccountingManager accounting;
    public final ChestManager chests;
    public final SavingsManager savings;
    public final AcademyManager academy;
    public final LoanManager loans;
    public final AcademyCoinManager academyCoins;
    public final GradeManager grades;
    public final HouseManager houses;
    public final EconomyScheduler scheduler;

    public Economy(Database db, Consumer<String> log) {
        this.db = db;
        players = new PlayerManager(db);
        companies = new CompanyManager(db);
        employees = new EmployeeManager(db);
        bank = new BankManager(db);
        transactions = new TransactionManager(db);
        payroll = new PayrollManager(db);
        tax = new TaxManager(db);
        treasury = new TreasuryManager(db);
        announcements = new AnnouncementManager(db);
        invoices = new InvoiceManager(db);
        notifications = new NotificationManager(db);
        admin = new AdminManager(db);
        census = new CensusManager(db);
        staff = new RoyalStaffManager(db);
        stock = new StockManager(db);
        recipes = new RecipeManager(db);
        services = new ServiceManager(db);
        sales = new SalesManager(db, invoices);
        buybacks = new BuybackManager(db);
        accounting = new AccountingManager(db);
        chests = new ChestManager(db);
        savings = new SavingsManager(db);
        academy = new AcademyManager(db);
        loans = new LoanManager(db);
        academyCoins = new AcademyCoinManager(db);
        grades = new GradeManager(db);
        houses = new HouseManager(db);
        scheduler = new EconomyScheduler(db, tax, payroll, invoices, notifications, savings, System::currentTimeMillis, log);
        scheduler.loans(loans);
        scheduler.houses(houses);
    }
}
